/** Mirrors the shader math in GlRenderer and asserts known reference values. */
public class CheckMath {
    static double pqOetf(double nits) {
        double y = Math.min(1, Math.max(0, nits / 10000.0));
        double p = Math.pow(y, 0.1593017578125);
        return Math.pow((0.8359375 + 18.8515625 * p) / (1.0 + 18.6875 * p), 78.84375);
    }

    static double pqEotf(double e) {
        double p = Math.pow(Math.min(1, Math.max(0, e)), 1.0 / 78.84375);
        double num = Math.max(p - 0.8359375, 0);
        double den = Math.max(18.8515625 - 18.6875 * p, 1e-6);
        return 10000.0 * Math.pow(num / den, 1.0 / 0.1593017578125);
    }

    static double invOetf709(double v) {
        return v < 0.081 ? v / 4.5 : Math.pow((v + 0.099) / 1.099, 1.0 / 0.45);
    }

    static double oetf709(double lin) {
        return lin < 0.018 ? lin * 4.5 : 1.099 * Math.pow(Math.max(lin, 0), 0.45) - 0.099;
    }

    static void near(String what, double got, double want, double tol) {
        if (Math.abs(got - want) > tol) {
            throw new AssertionError(what + ": got " + got + ", want " + want);
        }
        System.out.printf("  ok  %-32s %.5f%n", what, got);
    }

    public static void main(String[] a) {
        // BT.2100 PQ reference code values
        near("PQ(100 nits)", pqOetf(100), 0.5081, 0.001);
        near("PQ(1000 nits)", pqOetf(1000), 0.7518, 0.001);
        near("PQ(10000 nits)", pqOetf(10000), 1.0, 1e-6);
        near("PQ(0 nits)", pqOetf(0), 0.0, 1e-6);
        // round trip: code 0.7518 must decode back to ~1000 nits
        near("EOTF(PQ(1000))", pqEotf(0.7518), 1000, 12);
        // BT.709 OETF round trip
        near("709 round trip 0.5", oetf709(invOetf709(0.5)), 0.5, 1e-3);
        near("709 white", invOetf709(1.0), 1.0, 1e-3);

        // inverse tone map: white slides 100..1000 nits, highlights always 4x above it
        double strength = 1.0, y = 1.0;
        double white = 100.0 + 900.0 * strength;
        double boost = 1.0 + 3.0 * Math.pow(y, 3);
        near("SDR white -> nits", white * boost, 4000, 1e-6);
        y = 0.18;
        boost = 1.0 + 3.0 * Math.pow(y, 3);
        near("18% grey -> nits", white * 0.18 * boost, 183.1, 0.5);
        // the BT.2408 reference white lands at 81% of the slider
        near("strength for 203 nits", 100.0 + 900.0 * 0.1144, 203, 0.5);

        // slider percent -> peak nits: 100% is the old 1000-nit ceiling, 400% is 4000
        for (int[] c : new int[][]{{40, 400}, {100, 1000}, {250, 2500}, {400, 4000}}) {
            double st = (c[0] - 40) / 360.0;
            near("peak nits at " + c[0] + "%", (100.0 + 900.0 * st) * 4, c[1], 1e-6);
        }

        // HDR->SDR: 1000 nit white must land below clipping
        double x = 1000 / 203.0;
        double toned = (x * (2.51 * x + 0.03)) / (x * (2.43 * x + 0.59) + 0.14);
        if (toned > 1.0) throw new AssertionError("tonemap clips: " + toned);
        System.out.printf("  ok  %-32s %.5f%n", "1000 nit -> SDR linear", toned);

        // matrix sanity: 2020 white -> 709 white
        double[] lin = {1, 1, 1};
        double[] m = {1.6605, -0.1246, -0.0182, -0.5876, 1.1329, -0.1006, -0.0728, -0.0083, 1.1187};
        for (int i = 0; i < 3; i++) {
            double v = m[i] * lin[0] + m[3 + i] * lin[1] + m[6 + i] * lin[2];
            near("2020 white -> 709 ch" + i, v, 1.0, 0.01);
        }
        System.out.println("all checks passed");
    }
}
