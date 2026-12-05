import java.awt.*;
import java.awt.geom.*;
import java.awt.image.BufferedImage;
import java.io.File;
import javax.imageio.ImageIO;

/** Launcher icon drawn with Java2D: a highlight sun in a dark expressive squircle. */
public class MakeIcon {
    public static void main(String[] a) throws Exception {
        String root = a.length > 0 ? a[0] : "res";
        int[] sizes = {48, 72, 96, 144, 192};
        String[] dirs = {"mipmap-mdpi", "mipmap-hdpi", "mipmap-xhdpi", "mipmap-xxhdpi", "mipmap-xxxhdpi"};
        for (int i = 0; i < sizes.length; i++) draw(sizes[i], new File(root, dirs[i] + "/ic_launcher.png"));
    }

    static void draw(int S, File out) throws Exception {
        BufferedImage im = new BufferedImage(S, S, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = im.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        double k = S / 100.0;

        g.setPaint(new GradientPaint(0, 0, new Color(0x1B1626), S, S, new Color(0x0E0C14)));
        g.fill(new RoundRectangle2D.Double(0, 0, S, S, 30 * k, 30 * k));

        // glow behind the sun
        for (int i = 6; i >= 1; i--) {
            int alpha = (int) (10 + (7 - i) * 8);
            g.setColor(new Color(160, 120, 255, alpha));
            double r = (16 + i * 5) * k;
            g.fill(new Ellipse2D.Double(50 * k - r, 46 * k - r, 2 * r, 2 * r));
        }

        // sun disc: HDR gradient
        g.setPaint(new GradientPaint((float)(30 * k), (float)(20 * k), new Color(0xFFE7A8), (float)(70 * k), (float)(70 * k), new Color(0xFF8BC8)));
        g.fill(new Ellipse2D.Double(28 * k, 24 * k, 44 * k, 44 * k));

        // play triangle
        g.setColor(new Color(0x14121A));
        g.fill(new Path2D.Double() {{
            moveTo(44 * k, 36 * k); lineTo(64 * k, 46 * k); lineTo(44 * k, 56 * k); closePath();
        }});

        // horizon bars: SDR -> HDR ramp
        for (int i = 0; i < 4; i++) {
            g.setColor(new Color(233, 221, 255, 90 + i * 45));
            g.fill(new RoundRectangle2D.Double((24 + i * 13) * k, 76 * k, 11 * k, 5 * k, 2.5 * k, 2.5 * k));
        }

        g.dispose();
        out.getParentFile().mkdirs();
        ImageIO.write(im, "png", out);
    }
}
