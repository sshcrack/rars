package rars.venus;

import javax.swing.*;
import javax.swing.plaf.FontUIResource;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Works around broken logical fonts ("Dialog", "SansSerif") on Linux.
 * <p>
 * Java resolves its logical fonts through fontconfig. If fontconfig maps
 * {@code sans-serif} to a font Java cannot measure (most commonly a color
 * emoji font such as Noto Color Emoji), every Swing font reports a height of
 * 0. Menus, tabs and labels then collapse and their text gets clipped.
 * <p>
 * This class detects that situation and replaces every font in the Swing
 * defaults with a working physical font of the same style and size.
 */
public final class UIFontFix {
    /** Characters the replacement font must contain (umlauts, arrows used in help texts, ...). */
    private static final String REQUIRED_GLYPHS = "File Edit Run 0123456789 \u00e4\u00f6\u00fc\u00df\u00b7\u2192\u21b5";

    private static final String[] PREFERRED_FAMILIES = {
            "Ubuntu Sans", "Ubuntu", "Cantarell", "Noto Sans", "DejaVu Sans",
            "Liberation Sans", "Open Sans", "Roboto", "Arial", "Helvetica", "FreeSans"
    };

    private UIFontFix() {
    }

    /** Must be called on the EDT before any Swing component is created. */
    public static void applyIfNeeded() {
        if (isUsable(new Font(Font.DIALOG, Font.PLAIN, 12))) {
            return;
        }
        String family = findUsableFamily();
        if (family == null) {
            System.err.println("RARS: default UI font is broken and no usable replacement was found.");
            return;
        }
        UIDefaults defaults = UIManager.getDefaults();
        // Copy the keys first: put() while iterating the live table is not safe.
        List<Object> keys = new ArrayList<>(defaults.keySet());
        for (Object key : keys) {
            Object value = defaults.get(key);
            if (value instanceof Font) {
                Font old = (Font) value;
                defaults.put(key, new FontUIResource(family, old.getStyle(), old.getSize()));
            }
        }
    }

    private static String findUsableFamily() {
        Set<String> installed = new HashSet<>(Arrays.asList(
                GraphicsEnvironment.getLocalGraphicsEnvironment().getAvailableFontFamilyNames()));
        for (String family : PREFERRED_FAMILIES) {
            Font font = new Font(family, Font.PLAIN, 12);
            if (installed.contains(family) && isUsable(font) && font.canDisplayUpTo(REQUIRED_GLYPHS) == -1) {
                return family;
            }
        }
        for (String family : installed) {
            String lower = family.toLowerCase();
            if (lower.contains("emoji") || lower.contains("symbol") || lower.contains("mono")) {
                continue;
            }
            Font font = new Font(family, Font.PLAIN, 12);
            if (isUsable(font) && font.canDisplayUpTo(REQUIRED_GLYPHS) == -1) {
                return family;
            }
        }
        // last resort: a usable font even without the extra symbols
        for (String family : PREFERRED_FAMILIES) {
            if (installed.contains(family) && isUsable(new Font(family, Font.PLAIN, 12))) {
                return family;
            }
        }
        return null;
    }

    private static boolean isUsable(Font font) {
        Graphics2D g = new BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB).createGraphics();
        try {
            FontMetrics metrics = g.getFontMetrics(font);
            return metrics.getHeight() > 0 && metrics.getAscent() > 0 && metrics.stringWidth("File") > 0;
        } finally {
            g.dispose();
        }
    }
}
