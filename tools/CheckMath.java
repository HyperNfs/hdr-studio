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

    // the shader, in Java
    static double peakNits(double s) {
        return 400.0 + 3600.0 * s;
    }

    static double WHITE = 203.0;   // BT.2408 reference white, fixed

    static double whiteNits(double s) {
        return WHITE;
    }

    static double gain(double y, double s) {
        double t = Math.max(0, Math.min(1, (y - 0.9) / 0.1));
        t = t * t * (3 - 2 * t);
        return 1.0 + (peakNits(s) / whiteNits(s) - 1.0) * t;
    }

    // HLG signal -> display nits, BT.2100 OETF inverse plus the 1.2 system gamma
    static double hlgNits(double e) {
        double y = e < 0.5 ? e * e / 3.0 : (Math.exp((e - 0.55991073) / 0.17883277) + 0.28466892) / 12.0;
        return 1000.0 * y * Math.pow(Math.max(y, 1e-5), 0.2);
    }

    // the 8-bit fallback path: display nits -> HLG signal, OOTF undone first
    static double hlgSignal(double nits) {
        double n = nits / 1000.0;
        double l = n * Math.pow(Math.max(n, 1e-5), -1.0 / 6.0); // OOTF y^1.2, inverted
        l = Math.max(0, Math.min(1, l));
        return l <= 1.0 / 12.0 ? Math.sqrt(3.0 * l)
                : 0.17883277 * Math.log(12.0 * l - 0.28466892) + 0.55991073;
    }

    static void near(String what, double got, double want, double tol) {
        if (Math.abs(got - want) > tol) {
            throw new AssertionError(what + ": got " + got + ", want " + want);
        }
        System.out.printf("  ok  %-32s %.5f%n", what, got);
    }

    public static void main(String[] a) {
        // HLG: 75 % signal is the diffuse-white 203 nits on a 1000-nit display
        near("HLG(0.75) nits", hlgNits(0.75), 203.1, 0.5);
        near("HLG(1.0) nits", hlgNits(1.0), 1000, 1);
        near("HLG(0.0) nits", hlgNits(0.0), 0, 1e-9);
        near("HLG(0.5) nits", hlgNits(0.5), 1000 * (1.0 / 12.0) * Math.pow(1.0 / 12.0, 0.2), 1e-6);
        // the 8-bit fallback must round-trip: nits -> HLG signal -> nits
        near("HLG encode/decode 203", hlgNits(hlgSignal(203)), 203, 0.5);
        near("HLG encode/decode 1000", hlgNits(hlgSignal(1000)), 1000, 1);
        near("HLG encode/decode 25", hlgNits(hlgSignal(25)), 25, 0.2);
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

        // inverse tone map: an SDR pixel keeps y * 203 nits exactly, and only the top
        // tenth of the range is stretched towards the peak (smoothstep knee at 0.9)
        for (double s : new double[]{0.0, 0.5833, 1.0}) {
            double peak = peakNits(s), white = WHITE;
            near("gain at SDR white, s=" + s, gain(1.0, s), peak / white, 1e-9);
            near("nits at SDR white, s=" + s, white * gain(1.0, s), peak, 1e-6);
            near("midtones untouched at 0.5, s=" + s, gain(0.5, s), 1.0, 1e-9);
            near("black stays black, s=" + s, white * 0.0 * gain(0.0, s), 0.0, 1e-9);
            near("18% grey, s=" + s, white * 0.18 * gain(0.18, s), 0.18 * white, 0.0);
            // monotonic: brighter source must never produce darker output
            double prev = -1;
            for (int i = 0; i <= 400; i++) {
                double y = i / 400.0, n = white * y * gain(y, s);
                if (n < prev - 1e-9) throw new AssertionError("not monotonic at y=" + y);
                prev = n;
            }
            // and it must not accelerate in the midtones
            near("midtone slope, s=" + s, (white * 0.6 * gain(0.6, s) - white * 0.4 * gain(0.4, s)) / (0.2 * white),
                    1.0, 1e-9);
            near("nothing moves below the knee, s=" + s, gain(0.89, s), 1.0, 1e-9);
        }
        System.out.printf("  ok  %-32s %.1f nits (SDR white == reference)%n", "diffuse white", WHITE);

        // slider percent -> peak nits: 100% is the old 1000-nit ceiling, 400% is 4000
        for (int[] c : new int[][]{{40, 400}, {100, 1000}, {200, 2000}, {400, 4000}}) {
            near("peak nits at " + c[0] + "%", peakNits((c[0] - 40) / 360.0), c[1], 1e-6);
            // 203 nits of white against that peak must stay a real HDR grade, not a wash
            double hr = c[1] / WHITE;
            if (hr < 1.9 || hr > 20.0) throw new AssertionError("headroom out of range at " + c[0] + "%: " + hr);
            System.out.printf("  ok  %-32s %.2fx%n", "headroom at " + c[0] + "%", hr);
        }
        // a midtone must be identical at every slider position (colour must not follow brightness)
        near("mid grey independent of slider", gain(0.5, 0.0), gain(0.5, 1.0), 1e-9);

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
