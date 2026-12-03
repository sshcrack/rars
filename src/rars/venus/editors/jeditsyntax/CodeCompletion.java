package rars.venus.editors.jeditsyntax;

import rars.Globals;
import rars.Settings;
import rars.assembler.Directives;
import rars.riscv.BasicInstruction;
import rars.riscv.Instruction;
import rars.riscv.hardware.ControlAndStatusRegisterFile;
import rars.riscv.hardware.FloatingPointRegisterFile;
import rars.riscv.hardware.Register;
import rars.riscv.hardware.RegisterFile;

import javax.swing.*;
import javax.swing.border.CompoundBorder;
import javax.swing.border.EmptyBorder;
import javax.swing.border.LineBorder;
import java.awt.*;
import java.awt.event.*;
import java.util.*;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * IDE-style code assistance for the RISC-V editor:
 * <ul>
 * <li>context-aware completion list (instructions, directives, registers, labels, CSRs, rounding modes),
 * opened automatically while typing or manually with Ctrl+Space</li>
 * <li>signature hint showing the operand layout of the instruction being written</li>
 * <li>hover tool tips for registers and labels</li>
 * <li>Ctrl+click on a label jumps to its definition</li>
 * </ul>
 */
public class CodeCompletion {

    // ------------------------------------------------------------------ model

    enum Kind {
        INSTRUCTION("I", new Color(0x3b78d8)),
        PSEUDO("P", new Color(0x8e5bd6)),
        DIRECTIVE("D", new Color(0xd9822b)),
        REGISTER("R", new Color(0x2e9e5b)),
        FP_REGISTER("F", new Color(0x1c9aa6)),
        CSR("C", new Color(0x9c6b3c)),
        LABEL("L", new Color(0xd04c5d)),
        CONSTANT("E", new Color(0xc0507e)),
        ROUNDING("M", new Color(0x777777));

        final String badge;
        final Color color;

        Kind(String badge, Color color) {
            this.badge = badge;
            this.color = color;
        }
    }

    static final class Item {
        final String name;
        final Kind kind;
        final String detail;   // short text shown at the right of the list row
        final String doc;      // HTML body shown in the documentation pane
        boolean secondary;     // numeric register alias (x5, f10): listed after ABI names
        int score;

        Item(String name, Kind kind, String detail, String doc) {
            this.name = name;
            this.kind = kind;
            this.detail = detail;
            this.doc = doc;
        }
    }

    /** Operand slot types derived from instruction example formats. */
    private enum Slot {INT_REG, FP_REG, CSR, ROUNDING, LABEL, IMMEDIATE}

    private enum Mode {MNEMONIC, OPERAND}

    private static final class Context {
        Mode mode;
        int wordStart;
        String word;
        String mnemonic;      // only in OPERAND mode
        int operandIndex;     // only in OPERAND mode
        boolean inParens;     // caret inside "(...)" of an address operand
        int mnemonicOffset;   // document offset of the mnemonic
    }

    private static final Pattern LEADING_LABELS = Pattern.compile("^\\s*(?:[A-Za-z_.$][\\w.$]*\\s*:\\s*)*");
    private static final Pattern MNEMONIC_AND_OPERANDS = Pattern.compile("^([A-Za-z_.][\\w.]*)(\\s+(.*))?$", Pattern.DOTALL);
    private static final Pattern LABEL_DEFINITION = Pattern.compile("\\G\\s*([A-Za-z_.$][\\w.$]*)\\s*:");
    private static final Pattern EQV_DEFINITION = Pattern.compile("^\\s*(?:[A-Za-z_.$][\\w.$]*\\s*:\\s*)*\\.eqv\\s+([A-Za-z_.$][\\w.$]*)\\s*,?\\s*(.*)$");
    private static final Pattern INT_REG = Pattern.compile("^(x\\d+|zero|ra|sp|gp|tp|fp|t\\d|s\\d+|a\\d)$");
    private static final Pattern FP_REG = Pattern.compile("^(f\\d+|ft\\d+|fs\\d+|fa\\d+)$");
    private static final String[] ROUNDING_MODES = {"rne", "rtz", "rdn", "rup", "rmm", "dyn"};
    private static final String[] ROUNDING_DOCS = {
            "Round to nearest, ties to even", "Round towards zero", "Round down (towards -infinity)",
            "Round up (towards +infinity)", "Round to nearest, ties to max magnitude",
            "Use the dynamic rounding mode from the frm CSR"};
    private static final int MAX_ITEMS = 250;

    // ------------------------------------------------------------------ state

    private final JEditTextArea textArea;
    private JWindow listWindow;
    private JList<Item> list;
    private JScrollPane listScroll;
    private DefaultListModel<Item> listModel;
    private JLabel docLabel;
    private JScrollPane docScroll;
    private JWindow hintWindow;
    private JLabel hintLabel;
    private boolean manual;            // list was opened with Ctrl+Space
    private int listLine = -1;
    private boolean updatePending;

    // instruction index cache
    private static List<Instruction> indexedList;
    private static int indexedSize;
    private static boolean indexedExtended;
    private static TreeMap<String, List<Instruction>> instructionsByMnemonic = new TreeMap<>();

    public CodeCompletion(JEditTextArea textArea) {
        this.textArea = textArea;
        textArea.addCaretListener(e -> scheduleUpdate());
        textArea.addFocusListener(new FocusAdapter() {
            @Override
            public void focusLost(FocusEvent e) {
                hideAll();
            }
        });
        textArea.addHierarchyListener(e -> {
            if ((e.getChangeFlags() & HierarchyEvent.SHOWING_CHANGED) != 0 && !textArea.isShowing()) {
                hideAll();
            }
        });
        textArea.addMouseWheelListener(e -> hideAll());
        textArea.addHierarchyBoundsListener(new HierarchyBoundsAdapter() {
            @Override
            public void ancestorMoved(HierarchyEvent e) {
                hideAll();
            }

            @Override
            public void ancestorResized(HierarchyEvent e) {
                hideAll();
            }
        });
    }

    // ------------------------------------------------------------------ public hooks called by JEditTextArea

    /**
     * Called before the input handler sees a KEY_PRESSED event.
     *
     * @return true if the event was consumed by code completion
     */
    public boolean keyPressed(KeyEvent evt) {
        int code = evt.getKeyCode();
        int mods = evt.getModifiersEx() & (InputEvent.CTRL_DOWN_MASK | InputEvent.ALT_DOWN_MASK
                | InputEvent.SHIFT_DOWN_MASK | InputEvent.META_DOWN_MASK);
        if (code == KeyEvent.VK_SPACE && mods == InputEvent.CTRL_DOWN_MASK) {
            showManual();
            return true;
        }
        if (code == KeyEvent.VK_SPACE && mods == (InputEvent.CTRL_DOWN_MASK | InputEvent.SHIFT_DOWN_MASK)) {
            updateHint(true);
            return true;
        }
        if (isListVisible()) {
            switch (code) {
                case KeyEvent.VK_UP:
                    moveSelection(-1);
                    return true;
                case KeyEvent.VK_DOWN:
                    moveSelection(1);
                    return true;
                case KeyEvent.VK_PAGE_UP:
                    moveSelection(-Math.max(1, list.getVisibleRowCount() - 1));
                    return true;
                case KeyEvent.VK_PAGE_DOWN:
                    moveSelection(Math.max(1, list.getVisibleRowCount() - 1));
                    return true;
                case KeyEvent.VK_ENTER:
                case KeyEvent.VK_TAB:
                    if (mods == 0) {
                        if (code == KeyEvent.VK_ENTER && selectedEqualsTypedWord()) {
                            hideList(); // word already complete: let Enter insert a new line
                            return false;
                        }
                        acceptSelected(code == KeyEvent.VK_TAB ? "\t" : " ");
                        return true;
                    }
                    break;
                case KeyEvent.VK_ESCAPE:
                    hideList();
                    return true;
                default:
                    break;
            }
        }
        if (code == KeyEvent.VK_ESCAPE && isHintVisible()) {
            hideHint();
            return true;
        }
        return false;
    }

    private boolean selectedEqualsTypedWord() {
        Item item = list.getSelectedValue();
        Context ctx = analyze();
        return item != null && ctx != null && item.name.equalsIgnoreCase(ctx.word);
    }

    /** Returns true if a KEY_TYPED event must be swallowed (the space of Ctrl+Space). */
    public boolean swallowKeyTyped(KeyEvent evt) {
        return evt.getKeyChar() == ' ' && (evt.getModifiersEx() & InputEvent.CTRL_DOWN_MASK) != 0;
    }

    /** Called after a character has been inserted by typing. */
    public void charTyped(char c) {
        if (!textArea.isEditable()) {
            return;
        }
        if (isWordChar(c)) {
            Context ctx = analyze();
            if (ctx == null) {
                hideList();
                return;
            }
            if (!isListVisible() && autoPopupEnabled() && ctx.word.length() >= minimumPrefix(ctx)) {
                manual = false;
                refreshList(ctx);
            }
        } else {
            hideList();
        }
        if (c == ' ' || c == '\t' || c == ',' || c == '(') {
            updateHint(autoPopupEnabled());
        } else if (isWordChar(c)) {
            updateHint(false);
        } else {
            hideHint();
        }
    }

    public void hideAll() {
        hideList();
        hideHint();
    }

    /**
     * Tool tip for the word at the given position if it is a register or a label.
     */
    public String getHoverToolTip(int line, int offset) {
        String lineText = textArea.getLineText(line);
        if (lineText == null || offset > lineText.length()) {
            return null;
        }
        int commentStart = commentStart(lineText);
        if (commentStart >= 0 && offset > commentStart) {
            return null;
        }
        int start = offset, end = offset;
        while (start > 0 && isWordChar(lineText.charAt(start - 1))) start--;
        while (end < lineText.length() && isWordChar(lineText.charAt(end))) end++;
        if (start == end) {
            return null;
        }
        String word = lineText.substring(start, end);
        String registerDoc = registerDoc(word);
        if (registerDoc != null) {
            return "<html>" + registerDoc + "</html>";
        }
        Definition def = scanDefinitions().get(word);
        if (def != null && def.line != line) {
            return "<html><b>" + esc(word) + "</b> &nbsp;<font color='gray'>" + (def.isConstant ? ".eqv constant" : "label")
                    + " &middot; line " + (def.line + 1) + "</font><br><tt>" + esc(def.lineText.trim()) + "</tt>"
                    + "<br><font color='gray'>Ctrl+click to go to definition</font></html>";
        }
        return null;
    }

    /**
     * Ctrl+click handling: jump to the definition of the label under the mouse.
     *
     * @return true if a definition was found and the caret moved
     */
    public boolean gotoDefinitionAt(int line, int offset) {
        String lineText = textArea.getLineText(line);
        if (lineText == null || offset > lineText.length()) {
            return false;
        }
        int start = offset, end = offset;
        while (start > 0 && isWordChar(lineText.charAt(start - 1))) start--;
        while (end < lineText.length() && isWordChar(lineText.charAt(end))) end++;
        if (start == end) {
            return false;
        }
        Definition def = scanDefinitions().get(lineText.substring(start, end));
        if (def == null) {
            return false;
        }
        hideAll();
        textArea.select(def.offset, def.offset + def.name.length());
        int defLine = textArea.getLineOfOffset(def.offset);
        // put the definition roughly in the upper third of the view
        int first = Math.max(0, defLine - textArea.getVisibleLines() / 3);
        if (defLine < textArea.getFirstLine() || defLine >= textArea.getFirstLine() + textArea.getVisibleLines()) {
            textArea.setFirstLine(first);
        }
        return true;
    }

    // ------------------------------------------------------------------ context analysis

    private Context analyze() {
        int caret = textArea.getCaretPosition();
        if (textArea.getSelectionStart() != textArea.getSelectionEnd()) {
            return null;
        }
        int line = textArea.getCaretLine();
        int lineStart = textArea.getLineStartOffset(line);
        String before = textArea.getText(lineStart, caret - lineStart);
        if (before == null || commentStart(before) >= 0 || insideString(before)) {
            return null;
        }
        int ws = before.length();
        while (ws > 0 && isWordChar(before.charAt(ws - 1))) ws--;
        Context ctx = new Context();
        ctx.word = before.substring(ws);
        ctx.wordStart = lineStart + ws;
        // a word directly after '%' (e.g. %hi) is not completed
        if (ws > 0 && before.charAt(ws - 1) == '%') {
            return null;
        }
        String head = before.substring(0, ws);
        Matcher labels = LEADING_LABELS.matcher(head);
        int restStart = labels.find() ? labels.end() : 0;
        String rest = head.substring(restStart);
        if (rest.isEmpty()) {
            ctx.mode = Mode.MNEMONIC;
            return ctx;
        }
        Matcher m = MNEMONIC_AND_OPERANDS.matcher(rest);
        if (!m.matches() || m.group(2) == null) {
            return null;
        }
        ctx.mode = Mode.OPERAND;
        ctx.mnemonic = m.group(1);
        ctx.mnemonicOffset = lineStart + restStart;
        String operands = m.group(3) == null ? "" : m.group(3);
        int depth = 0, index = 0;
        for (int i = 0; i < operands.length(); i++) {
            char c = operands.charAt(i);
            if (c == '(') depth++;
            else if (c == ')') depth = Math.max(0, depth - 1);
            else if (c == ',' && depth == 0) index++;
        }
        ctx.operandIndex = index;
        ctx.inParens = depth > 0;
        return ctx;
    }

    private static int commentStart(String text) {
        boolean inString = false;
        char quote = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (inString) {
                if (c == '\\') i++;
                else if (c == quote) inString = false;
            } else if (c == '"' || c == '\'') {
                inString = true;
                quote = c;
            } else if (c == '#') {
                return i;
            }
        }
        return -1;
    }

    private static boolean insideString(String text) {
        boolean inString = false;
        char quote = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (inString) {
                if (c == '\\') i++;
                else if (c == quote) inString = false;
            } else if (c == '"' || c == '\'') {
                inString = true;
                quote = c;
            }
        }
        return inString;
    }

    static boolean isWordChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '.' || c == '$';
    }

    private boolean autoPopupEnabled() {
        return Globals.getSettings().getBooleanSetting(Settings.Bool.POPUP_INSTRUCTION_GUIDANCE);
    }

    private int minimumPrefix(Context ctx) {
        if (ctx.mode == Mode.MNEMONIC) {
            return ctx.word.startsWith(".") ? 1 : Math.max(1, Globals.getSettings().getEditorPopupPrefixLength());
        }
        return 1;
    }

    // ------------------------------------------------------------------ candidates

    private static synchronized void ensureInstructionIndex() {
        List<Instruction> all = Globals.instructionSet.getInstructionList();
        boolean extended = Globals.getSettings().getBooleanSetting(Settings.Bool.EXTENDED_ASSEMBLER_ENABLED);
        if (all == indexedList && all.size() == indexedSize && extended == indexedExtended) {
            return;
        }
        TreeMap<String, List<Instruction>> map = new TreeMap<>();
        for (Instruction inst : all) {
            if (!extended && !(inst instanceof BasicInstruction)) {
                continue;
            }
            map.computeIfAbsent(inst.getName().toLowerCase(), k -> new ArrayList<>()).add(inst);
        }
        instructionsByMnemonic = map;
        indexedList = all;
        indexedSize = all.size();
        indexedExtended = extended;
    }

    private List<Item> candidates(Context ctx) {
        List<Item> items = new ArrayList<>();
        if (ctx.mode == Mode.MNEMONIC) {
            if (!ctx.word.startsWith(".")) {
                ensureInstructionIndex();
                for (Map.Entry<String, List<Instruction>> e : instructionsByMnemonic.entrySet()) {
                    items.add(instructionItem(e.getKey(), e.getValue()));
                }
            }
            for (Directives d : Directives.getDirectiveList()) {
                items.add(new Item(d.getName(), Kind.DIRECTIVE, "directive",
                        "<b>" + esc(d.getName()) + "</b><br>" + esc(d.getDescription())));
            }
            return items;
        }

        // operand position
        EnumSet<Slot> slots;
        if (ctx.mnemonic.startsWith(".")) {
            slots = EnumSet.of(Slot.LABEL);
        } else if (ctx.inParens) {
            slots = EnumSet.of(Slot.INT_REG);
        } else {
            slots = slotsFor(ctx.mnemonic, ctx.operandIndex);
        }
        if (slots.contains(Slot.INT_REG)) {
            for (Register r : RegisterFile.getRegisters()) {
                items.add(new Item(r.getName(), Kind.REGISTER, "x" + r.getNumber(), registerDoc(r.getName())));
            }
            items.add(new Item("fp", Kind.REGISTER, "x8", registerDoc("fp")));
            for (int i = 0; i < 32; i++) {
                Item alias = new Item("x" + i, Kind.REGISTER, abiIntName(i), registerDoc("x" + i));
                alias.secondary = true;
                items.add(alias);
            }
        }
        if (slots.contains(Slot.FP_REG)) {
            for (Register r : FloatingPointRegisterFile.getRegisters()) {
                items.add(new Item(r.getName(), Kind.FP_REGISTER, "f" + r.getNumber(), registerDoc(r.getName())));
            }
            for (int i = 0; i < 32; i++) {
                Item alias = new Item("f" + i, Kind.FP_REGISTER, abiFloatName(i), registerDoc("f" + i));
                alias.secondary = true;
                items.add(alias);
            }
        }
        if (slots.contains(Slot.CSR)) {
            for (Register r : ControlAndStatusRegisterFile.getRegisters()) {
                items.add(new Item(r.getName(), Kind.CSR, String.format("0x%03x", r.getNumber()),
                        "<b>" + esc(r.getName()) + "</b> &nbsp;control and status register " + String.format("0x%03x", r.getNumber())));
            }
        }
        if (slots.contains(Slot.ROUNDING)) {
            for (int i = 0; i < ROUNDING_MODES.length; i++) {
                items.add(new Item(ROUNDING_MODES[i], Kind.ROUNDING, "rounding",
                        "<b>" + ROUNDING_MODES[i] + "</b><br>" + ROUNDING_DOCS[i]));
            }
        }
        if (slots.contains(Slot.LABEL) || slots.contains(Slot.IMMEDIATE)) {
            int caretLine = textArea.getCaretLine();
            for (Definition d : scanDefinitions().values()) {
                if (d.line == caretLine && d.name.equals(ctx.word)) {
                    continue;
                }
                if (slots.contains(Slot.LABEL) || d.isConstant) {
                    items.add(new Item(d.name, d.isConstant ? Kind.CONSTANT : Kind.LABEL, "line " + (d.line + 1),
                            "<b>" + esc(d.name) + "</b> &nbsp;<font color='gray'>" + (d.isConstant ? ".eqv constant" : "label")
                                    + " &middot; line " + (d.line + 1) + "</font><br><tt>" + esc(d.lineText.trim()) + "</tt>"));
                }
            }
        }
        return items;
    }

    private Item instructionItem(String mnemonic, List<Instruction> variants) {
        boolean basic = false;
        for (Instruction inst : variants) {
            if (inst instanceof BasicInstruction) {
                basic = true;
                break;
            }
        }
        String summary = shortDescription(variants.get(0).getDescription());
        return new Item(mnemonic, basic ? Kind.INSTRUCTION : Kind.PSEUDO, summary, instructionDoc(mnemonic, variants));
    }

    private static String instructionDoc(String mnemonic, List<Instruction> variants) {
        StringBuilder sb = new StringBuilder();
        Set<String> seen = new HashSet<>();
        for (Instruction inst : variants) {
            String format = normalizeFormat(inst.getExampleFormat());
            if (!seen.add(format)) {
                continue;
            }
            if (sb.length() > 0) sb.append("<br>");
            sb.append("<tt><b>").append(esc(format)).append("</b></tt>");
            if (!(inst instanceof BasicInstruction)) {
                sb.append(" <font color='gray'>(pseudo)</font>");
            }
            sb.append("<br>&nbsp;&nbsp;").append(esc(inst.getDescription()));
        }
        return sb.toString();
    }

    private EnumSet<Slot> slotsFor(String mnemonic, int index) {
        ensureInstructionIndex();
        List<Instruction> variants = instructionsByMnemonic.get(mnemonic.toLowerCase());
        EnumSet<Slot> slots = EnumSet.noneOf(Slot.class);
        if (variants == null) {
            // unknown mnemonic (e.g. a macro): offer the common choices
            slots.add(Slot.INT_REG);
            slots.add(Slot.FP_REG);
            slots.add(Slot.LABEL);
            return slots;
        }
        for (Instruction inst : variants) {
            String[] ops = operandsOf(inst.getExampleFormat());
            if (index < ops.length) {
                slots.add(classify(ops[index]));
            }
        }
        return slots;
    }

    private static Slot classify(String operand) {
        String op = operand.trim();
        if (op.startsWith("%")) return Slot.LABEL;
        int paren = op.indexOf('(');
        if (paren > 0) {
            return Slot.IMMEDIATE; // "-100(t2)": the part before the parenthesis
        }
        if (paren == 0) {
            return Slot.INT_REG;   // "(t2)"
        }
        if (INT_REG.matcher(op).matches()) return Slot.INT_REG;
        if (FP_REG.matcher(op).matches()) return Slot.FP_REG;
        if (op.equals("dyn")) return Slot.ROUNDING;
        if (op.equals("fcsr") || op.equals("fflags") || op.equals("frm")) return Slot.CSR;
        if (!op.isEmpty() && (Character.isDigit(op.charAt(0)) || op.charAt(0) == '-' || op.charAt(0) == '+')) {
            return Slot.IMMEDIATE;
        }
        return Slot.LABEL;
    }

    private static String[] operandsOf(String exampleFormat) {
        String format = exampleFormat.trim();
        int space = indexOfWhitespace(format);
        if (space < 0) {
            return new String[0];
        }
        String ops = format.substring(space).trim();
        if (ops.isEmpty()) {
            return new String[0];
        }
        String[] parts = ops.split(",");
        for (int i = 0; i < parts.length; i++) parts[i] = parts[i].trim();
        return parts;
    }

    private static String normalizeFormat(String exampleFormat) {
        String format = exampleFormat.trim();
        int space = indexOfWhitespace(format);
        if (space < 0) {
            return format;
        }
        String[] ops = operandsOf(format);
        return format.substring(0, space) + " " + String.join(", ", ops);
    }

    private static int indexOfWhitespace(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (Character.isWhitespace(s.charAt(i))) return i;
        }
        return -1;
    }

    private static String shortDescription(String description) {
        int sep = description.indexOf(':');
        String s = sep > 0 ? description.substring(0, sep) : description;
        return s.length() > 60 ? s.substring(0, 57) + "..." : s;
    }

    // ------------------------------------------------------------------ registers

    private static final String[] INT_ABI = {"zero", "ra", "sp", "gp", "tp", "t0", "t1", "t2", "s0", "s1",
            "a0", "a1", "a2", "a3", "a4", "a5", "a6", "a7", "s2", "s3", "s4", "s5", "s6", "s7", "s8", "s9",
            "s10", "s11", "t3", "t4", "t5", "t6"};

    private static String abiIntName(int i) {
        return INT_ABI[i];
    }

    private static String abiFloatName(int i) {
        if (i <= 7) return "ft" + i;
        if (i <= 9) return "fs" + (i - 8);
        if (i <= 17) return "fa" + (i - 10);
        if (i <= 27) return "fs" + (i - 16);
        return "ft" + (i - 20);
    }

    private static String intRole(int i) {
        switch (i) {
            case 0: return "Hard-wired zero";
            case 1: return "Return address";
            case 2: return "Stack pointer";
            case 3: return "Global pointer";
            case 4: return "Thread pointer";
            case 8: return "Saved register / frame pointer (callee-saved)";
            case 10: case 11: return "Function argument / return value";
            default:
                if (i >= 5 && i <= 7 || i >= 28) return "Temporary (caller-saved)";
                if (i == 9 || i >= 18 && i <= 27) return "Saved register (callee-saved)";
                return "Function argument (caller-saved)";
        }
    }

    private static String floatRole(int i) {
        if (i <= 7 || i >= 28) return "FP temporary (caller-saved)";
        if (i == 8 || i == 9 || i >= 18) return "FP saved register (callee-saved)";
        if (i <= 11) return "FP argument / return value";
        return "FP function argument (caller-saved)";
    }

    /** HTML description for a register name, or null if the word is not a register. */
    static String registerDoc(String word) {
        String w = word.toLowerCase();
        Matcher x = Pattern.compile("^x(\\d+)$").matcher(w);
        if (x.matches()) {
            int n = Integer.parseInt(x.group(1));
            if (n < 32) return "<b>x" + n + "</b> &nbsp;<font color='gray'>" + INT_ABI[n] + "</font><br>" + intRole(n);
            return null;
        }
        Matcher f = Pattern.compile("^f(\\d+)$").matcher(w);
        if (f.matches()) {
            int n = Integer.parseInt(f.group(1));
            if (n < 32) return "<b>f" + n + "</b> &nbsp;<font color='gray'>" + abiFloatName(n) + "</font><br>" + floatRole(n);
            return null;
        }
        if (w.equals("fp")) w = "s0";
        for (int i = 0; i < 32; i++) {
            if (INT_ABI[i].equals(w)) {
                return "<b>" + esc(word) + "</b> &nbsp;<font color='gray'>x" + i + "</font><br>" + intRole(i);
            }
        }
        for (int i = 0; i < 32; i++) {
            if (abiFloatName(i).equals(w)) {
                return "<b>" + esc(word) + "</b> &nbsp;<font color='gray'>f" + i + "</font><br>" + floatRole(i);
            }
        }
        return null;
    }

    // ------------------------------------------------------------------ labels

    private static final class Definition {
        String name;
        int line;
        int offset;
        String lineText;
        boolean isConstant;
    }

    private Map<String, Definition> scanDefinitions() {
        Map<String, Definition> defs = new LinkedHashMap<>();
        int lines = textArea.getLineCount();
        for (int line = 0; line < lines; line++) {
            String text = textArea.getLineText(line);
            if (text == null || text.isEmpty()) {
                continue;
            }
            int comment = commentStart(text);
            String code = comment >= 0 ? text.substring(0, comment) : text;
            int lineStart = textArea.getLineStartOffset(line);
            Matcher m = LABEL_DEFINITION.matcher(code);
            while (m.find()) {
                Definition d = new Definition();
                d.name = m.group(1);
                d.line = line;
                d.offset = lineStart + m.start(1);
                d.lineText = text;
                defs.putIfAbsent(d.name, d);
            }
            Matcher eqv = EQV_DEFINITION.matcher(code);
            if (eqv.matches()) {
                Definition d = new Definition();
                d.name = eqv.group(1);
                d.line = line;
                d.offset = lineStart + eqv.start(1);
                d.lineText = text;
                d.isConstant = true;
                defs.putIfAbsent(d.name, d);
            }
        }
        return defs;
    }

    // ------------------------------------------------------------------ matching

    private int score(String name, String word) {
        if (word.isEmpty()) return 3;
        String n = name.toLowerCase();
        String w = word.toLowerCase();
        if (n.equals(w)) return 0;
        if (n.startsWith(w)) return 1;
        if (n.contains(w)) return 2;
        int j = 0;
        for (int i = 0; i < n.length() && j < w.length(); i++) {
            if (n.charAt(i) == w.charAt(j)) j++;
        }
        boolean fuzzy = manual || w.length() >= 3;
        return fuzzy && j == w.length() ? 3 : -1;
    }

    private List<Item> filter(List<Item> items, String word) {
        List<Item> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Item item : items) {
            int s = score(item.name, word);
            if (s >= 0 && seen.add(item.kind + "\u0000" + item.name)) {
                item.score = s;
                out.add(item);
            }
        }
        out.sort((a, b) -> {
            if (a.score != b.score) return Integer.compare(a.score, b.score);
            if (a.kind != b.kind) return Integer.compare(kindOrder(a.kind), kindOrder(b.kind));
            if (a.secondary != b.secondary) return a.secondary ? 1 : -1;
            if (a.name.length() != b.name.length()) return Integer.compare(a.name.length(), b.name.length());
            return a.name.compareTo(b.name);
        });
        return out.size() > MAX_ITEMS ? out.subList(0, MAX_ITEMS) : out;
    }

    private static int kindOrder(Kind k) {
        switch (k) {
            case LABEL: return 0;
            case CONSTANT: return 1;
            case INSTRUCTION: return 2;
            case PSEUDO: return 3;
            case REGISTER: return 4;
            case FP_REGISTER: return 5;
            case DIRECTIVE: return 6;
            default: return 7;
        }
    }

    // ------------------------------------------------------------------ list popup

    private void showManual() {
        Context ctx = analyze();
        if (ctx == null) {
            return;
        }
        manual = true;
        refreshList(ctx);
        updateHint(false);
    }

    private void scheduleUpdate() {
        if (updatePending || (!isListVisible() && !isHintVisible())) {
            return;
        }
        updatePending = true;
        SwingUtilities.invokeLater(() -> {
            updatePending = false;
            if (isListVisible()) {
                Context ctx = analyze();
                if (ctx == null || textArea.getCaretLine() != listLine) {
                    hideList();
                } else if (ctx.word.isEmpty() && !manual) {
                    hideList();
                } else {
                    refreshList(ctx);
                }
            }
            if (isHintVisible()) {
                updateHint(false);
            }
        });
    }

    private void refreshList(Context ctx) {
        List<Item> items = filter(candidates(ctx), ctx.word);
        if (items.isEmpty()) {
            hideList();
            return;
        }
        // nothing to offer if the only suggestion is exactly what was typed
        if (!manual && items.size() == 1 && items.get(0).name.equalsIgnoreCase(ctx.word)) {
            hideList();
            return;
        }
        ensureListWindow();
        listModel.clear();
        for (Item item : items) listModel.addElement(item);
        list.setVisibleRowCount(Math.min(10, items.size()));
        listScroll.setPreferredSize(null);
        Dimension pref = listScroll.getPreferredSize();
        listScroll.setPreferredSize(new Dimension(460, pref.height));
        list.setSelectedIndex(0);
        list.ensureIndexIsVisible(0);
        updateDoc();
        listLine = textArea.getCaretLine();
        listWindow.pack();
        positionBelow(listWindow, ctx.wordStart);
        listWindow.setVisible(true);
    }

    private void ensureListWindow() {
        Window owner = SwingUtilities.getWindowAncestor(textArea);
        if (listWindow != null && listWindow.getOwner() == owner) {
            applyFonts();
            return;
        }
        listWindow = new JWindow(owner);
        listWindow.setFocusableWindowState(false);
        listWindow.setType(Window.Type.POPUP);

        listModel = new DefaultListModel<>();
        list = new JList<>(listModel);
        list.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        list.setCellRenderer(new ItemRenderer());
        list.setVisibleRowCount(10);
        list.setFocusable(false);
        list.addListSelectionListener(e -> updateDoc());
        list.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseClicked(MouseEvent e) {
                if (e.getClickCount() == 2) {
                    acceptSelected(" ");
                }
            }
        });
        listScroll = new JScrollPane(list, ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED,
                ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
        listScroll.setBorder(BorderFactory.createEmptyBorder());

        docLabel = new JLabel();
        docLabel.setVerticalAlignment(SwingConstants.TOP);
        docLabel.setBorder(new EmptyBorder(6, 8, 6, 8));
        docScroll = new JScrollPane(docLabel, ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED,
                ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
        Color separator = UIManager.getColor("Separator.foreground");
        docScroll.setBorder(BorderFactory.createMatteBorder(1, 0, 0, 0, separator != null ? separator : Color.GRAY));
        docScroll.getViewport().setBackground(tooltipBackground());
        docLabel.setOpaque(true);
        docLabel.setBackground(tooltipBackground());

        JLabel footer = new JLabel("Enter/Tab insert \u00B7 Esc close \u00B7 Ctrl+Space suggest \u00B7 Ctrl+click label: go to definition");
        footer.setBorder(new EmptyBorder(2, 8, 3, 8));
        footer.setForeground(Color.GRAY);
        footer.setFont(footer.getFont().deriveFont(Font.PLAIN, footer.getFont().getSize2D() - 1f));

        JPanel south = new JPanel(new BorderLayout());
        south.add(docScroll, BorderLayout.CENTER);
        south.add(footer, BorderLayout.SOUTH);
        south.setBackground(tooltipBackground());

        JPanel content = new JPanel(new BorderLayout());
        content.add(listScroll, BorderLayout.CENTER);
        content.add(south, BorderLayout.SOUTH);
        content.setBorder(new LineBorder(borderColor()));
        listWindow.setContentPane(content);
        applyFonts();
    }

    private void applyFonts() {
        Font editorFont = textArea.getPainter().getFont();
        list.setFont(editorFont);
        int rowHeight = Math.max(editorFont.getSize() + 8, list.getFontMetrics(editorFont).getHeight() + 4);
        list.setFixedCellHeight(rowHeight);
    }

    private void updateDoc() {
        if (docLabel == null) return;
        Item item = list.getSelectedValue();
        if (item == null) {
            docLabel.setText("");
            return;
        }
        docLabel.setText("<html><body style='width:420px'>" + item.doc + "</body></html>");
        int height = Math.min(170, docLabel.getPreferredSize().height + 4);
        Dimension current = docScroll.getPreferredSize();
        if (current == null || current.height != height) {
            docScroll.setPreferredSize(new Dimension(460, height));
            if (listWindow.isVisible()) {
                Point location = listWindow.getLocation();
                boolean above = location.y + 5 < screenPointForOffset(textArea.getCaretPosition(), false).y;
                int oldHeight = listWindow.getHeight();
                listWindow.pack();
                if (above) { // keep the bottom edge attached to the line
                    listWindow.setLocation(location.x, location.y + oldHeight - listWindow.getHeight());
                }
            }
        }
        SwingUtilities.invokeLater(() -> docScroll.getVerticalScrollBar().setValue(0));
    }

    private void moveSelection(int delta) {
        int size = listModel.getSize();
        if (size == 0) return;
        int idx = list.getSelectedIndex();
        int next;
        if (Math.abs(delta) == 1) {
            next = ((idx + delta) % size + size) % size; // wrap around
        } else {
            next = Math.max(0, Math.min(size - 1, idx + delta));
        }
        list.setSelectedIndex(next);
        list.ensureIndexIsVisible(next);
    }

    private void acceptSelected(String separatorIfInstruction) {
        Item item = list.getSelectedValue();
        Context ctx = analyze();
        hideList();
        if (item == null || ctx == null) {
            return;
        }
        int caret = textArea.getCaretPosition();
        // also replace the remainder of the word right of the caret
        int end = caret;
        int docLength = textArea.getDocumentLength();
        while (end < docLength) {
            String c = textArea.getText(end, 1);
            if (c == null || c.isEmpty() || !isWordChar(c.charAt(0))) break;
            end++;
        }
        String insert = item.name;
        boolean mnemonic = item.kind == Kind.INSTRUCTION || item.kind == Kind.PSEUDO || item.kind == Kind.DIRECTIVE;
        if (mnemonic && takesOperands(item)) {
            String next = end < docLength ? textArea.getText(end, 1) : "";
            if (next.isEmpty() || !Character.isWhitespace(next.charAt(0))) {
                insert += separatorIfInstruction;
            }
        }
        textArea.select(ctx.wordStart, end);
        textArea.setSelectedText(insert);
        if (mnemonic) {
            updateHint(true);
        }
    }

    private boolean takesOperands(Item item) {
        if (item.kind == Kind.DIRECTIVE) {
            String n = item.name;
            return !(n.equals(".data") || n.equals(".text") || n.equals(".kdata") || n.equals(".ktext")
                    || n.equals(".end_macro"));
        }
        ensureInstructionIndex();
        List<Instruction> variants = instructionsByMnemonic.get(item.name.toLowerCase());
        if (variants == null) return true;
        for (Instruction inst : variants) {
            if (operandsOf(inst.getExampleFormat()).length > 0) return true;
        }
        return false;
    }

    private boolean isListVisible() {
        return listWindow != null && listWindow.isVisible();
    }

    private void hideList() {
        if (listWindow != null && listWindow.isVisible()) {
            listWindow.setVisible(false);
        }
        listLine = -1;
    }

    // ------------------------------------------------------------------ signature hint

    private void updateHint(boolean allowShow) {
        Context ctx = analyze();
        if (ctx == null || ctx.mode != Mode.OPERAND || ctx.mnemonic.startsWith(".")) {
            hideHint();
            return;
        }
        if (!allowShow && !isHintVisible()) {
            return;
        }
        ensureInstructionIndex();
        List<Instruction> variants = instructionsByMnemonic.get(ctx.mnemonic.toLowerCase());
        if (variants == null) {
            hideHint();
            return;
        }
        StringBuilder sb = new StringBuilder("<html>");
        Set<String> seen = new LinkedHashSet<>();
        int shown = 0;
        for (Instruction inst : variants) {
            String[] ops = operandsOf(inst.getExampleFormat());
            String key = String.join(",", ops);
            if (!seen.add(key) || shown >= 8) continue;
            if (ops.length == 0) continue;
            boolean fits = ctx.operandIndex < ops.length;
            if (shown > 0) sb.append("<br>");
            sb.append("<tt>").append(fits ? "" : "<font color='gray'>").append("<b>").append(esc(ctx.mnemonic.toLowerCase())).append("</b> ");
            for (int i = 0; i < ops.length; i++) {
                if (i > 0) sb.append(", ");
                if (i == ctx.operandIndex) {
                    sb.append("<u><b><font color='#1a5fd0'>").append(esc(ops[i])).append("</font></b></u>");
                } else {
                    sb.append(esc(ops[i]));
                }
            }
            sb.append(fits ? "" : "</font>").append("</tt>");
            sb.append(" &nbsp;<font color='gray'>").append(esc(shortDescription(inst.getDescription())))
                    .append(inst instanceof BasicInstruction ? "" : " (pseudo)").append("</font>");
            shown++;
        }
        if (shown == 0) {
            hideHint();
            return;
        }
        sb.append("</html>");
        ensureHintWindow();
        hintLabel.setText(sb.toString());
        hintWindow.pack();
        positionAbove(hintWindow, ctx.mnemonicOffset);
        hintWindow.setVisible(true);
    }

    private void ensureHintWindow() {
        Window owner = SwingUtilities.getWindowAncestor(textArea);
        if (hintWindow != null && hintWindow.getOwner() == owner) {
            return;
        }
        hintWindow = new JWindow(owner);
        hintWindow.setFocusableWindowState(false);
        hintWindow.setType(Window.Type.POPUP);
        hintLabel = new JLabel();
        hintLabel.setOpaque(true);
        hintLabel.setBackground(tooltipBackground());
        hintLabel.setForeground(tooltipForeground());
        hintLabel.setBorder(new CompoundBorder(new LineBorder(borderColor()), new EmptyBorder(3, 6, 3, 6)));
        hintWindow.setContentPane(hintLabel);
    }

    private boolean isHintVisible() {
        return hintWindow != null && hintWindow.isVisible();
    }

    private void hideHint() {
        if (hintWindow != null && hintWindow.isVisible()) {
            hintWindow.setVisible(false);
        }
    }

    // ------------------------------------------------------------------ positioning

    private Point screenPointForOffset(int offset, boolean below) {
        int line = textArea.getLineOfOffset(offset);
        int x = textArea.offsetToX(line, offset - textArea.getLineStartOffset(line));
        int y = textArea.lineToY(line);
        if (below) {
            y += textArea.getPainter().getFontMetrics().getHeight();
        }
        Point p = new Point(x, y);
        SwingUtilities.convertPointToScreen(p, textArea.getPainter());
        return p;
    }

    private Rectangle screenBounds() {
        GraphicsConfiguration gc = textArea.getGraphicsConfiguration();
        if (gc == null) {
            return new Rectangle(Toolkit.getDefaultToolkit().getScreenSize());
        }
        Rectangle bounds = gc.getBounds();
        Insets insets = Toolkit.getDefaultToolkit().getScreenInsets(gc);
        return new Rectangle(bounds.x + insets.left, bounds.y + insets.top,
                bounds.width - insets.left - insets.right, bounds.height - insets.top - insets.bottom);
    }

    private void positionBelow(Window w, int offset) {
        Point p = screenPointForOffset(offset, true);
        p.x -= 24; // align item text (after the badge) with the word
        Rectangle screen = screenBounds();
        Dimension size = w.getSize();
        if (p.y + size.height > screen.y + screen.height) {
            Point top = screenPointForOffset(offset, false);
            p.y = top.y - size.height;
            if (isHintVisible()) hideHint(); // the hint would overlap
        }
        p.x = Math.max(screen.x, Math.min(p.x, screen.x + screen.width - size.width));
        w.setLocation(p);
    }

    private void positionAbove(Window w, int offset) {
        Point p = screenPointForOffset(offset, false);
        Rectangle screen = screenBounds();
        Dimension size = w.getSize();
        p.y -= size.height + 2;
        if (p.y < screen.y) {
            p = screenPointForOffset(offset, true);
            if (isListVisible()) {
                p.y += listWindow.getHeight();
            }
        }
        p.x = Math.max(screen.x, Math.min(p.x, screen.x + screen.width - size.width));
        w.setLocation(p);
    }

    // ------------------------------------------------------------------ rendering

    private static Color tooltipBackground() {
        Color c = UIManager.getColor("ToolTip.background");
        return c != null ? c : new Color(0xffffe1);
    }

    private static Color tooltipForeground() {
        Color c = UIManager.getColor("ToolTip.foreground");
        return c != null ? c : Color.BLACK;
    }

    private static Color borderColor() {
        Color c = UIManager.getColor("controlShadow");
        return c != null ? c : Color.GRAY;
    }

    static String esc(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length());
        for (char c : s.toCharArray()) {
            switch (c) {
                case '<': sb.append("&lt;"); break;
                case '>': sb.append("&gt;"); break;
                case '&': sb.append("&amp;"); break;
                case '"': sb.append("&quot;"); break;
                default: sb.append(c);
            }
        }
        return sb.toString();
    }

    private static final class Badge implements Icon {
        private Kind kind;

        @Override
        public void paintIcon(Component c, Graphics g, int x, int y) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            g2.setColor(kind.color);
            g2.fillRoundRect(x, y, 16, 16, 5, 5);
            g2.setColor(Color.WHITE);
            Font f = c.getFont().deriveFont(Font.BOLD, 11f);
            g2.setFont(f);
            FontMetrics fm = g2.getFontMetrics();
            int tx = x + (16 - fm.stringWidth(kind.badge)) / 2;
            int ty = y + (16 - fm.getHeight()) / 2 + fm.getAscent();
            g2.drawString(kind.badge, tx, ty);
            g2.dispose();
        }

        @Override
        public int getIconWidth() {
            return 16;
        }

        @Override
        public int getIconHeight() {
            return 16;
        }
    }

    private static final class ItemRenderer extends JPanel implements ListCellRenderer<Item> {
        private final JLabel name = new JLabel();
        private final JLabel detail = new JLabel();
        private final Badge badge = new Badge();

        ItemRenderer() {
            super(new BorderLayout(8, 0));
            setBorder(new EmptyBorder(0, 4, 0, 8));
            name.setIcon(badge);
            name.setIconTextGap(8);
            add(name, BorderLayout.WEST);
            add(detail, BorderLayout.CENTER);
            detail.setHorizontalAlignment(SwingConstants.RIGHT);
        }

        @Override
        public Component getListCellRendererComponent(JList<? extends Item> list, Item value, int index,
                                                      boolean isSelected, boolean cellHasFocus) {
            badge.kind = value.kind;
            name.setText(value.name);
            name.setFont(list.getFont().deriveFont(Font.BOLD));
            detail.setText(value.detail);
            Font uiFont = UIManager.getFont("Label.font");
            detail.setFont(uiFont != null ? uiFont.deriveFont(Font.PLAIN) : list.getFont());
            Color bg = isSelected ? list.getSelectionBackground() : list.getBackground();
            Color fg = isSelected ? list.getSelectionForeground() : list.getForeground();
            setBackground(bg);
            name.setForeground(fg);
            detail.setForeground(isSelected ? fg : Color.GRAY);
            return this;
        }
    }
}
