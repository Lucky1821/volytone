package dev.volytone;

/** The top speed of a flight, from the settings. No Minecraft in here, so that it can be tested. */
public final class Speeds {
    private Speeds() {
    }

    /** The lowest top speed there is (blocks/tick): VolytraFly's start speed, and never under 0.5 (10 blocks/second). */
    public static double floor(double vfStart) {
        return Math.max(0.5, vfStart);
    }

    /**
     * Top horizontal speed in blocks/tick.
     *
     * @param setting the speed setting in blocks/second; 0 = VolytraFly's own
     * @param vfSpeed VolytraFly's horizontal speed (blocks/tick)
     * @param vfStart VolytraFly's start speed (blocks/tick)
     */
    public static double top(double setting, double vfSpeed, double vfStart) {
        double s = setting > 0 ? setting / 20 : vfSpeed;
        return Math.max(floor(vfStart), s);
    }
}
