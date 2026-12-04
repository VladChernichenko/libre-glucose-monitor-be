package che.glucosemonitorbe.domain;

/** Per-food absorption factor: speed above 1 = slower, strength scales the carb effect. */
public record FoodFactor(double speed, double strength) {

    public static final FoodFactor NEUTRAL = new FoodFactor(1.0, 1.0);
    public static final double MIN_SPEED = 0.5;
    public static final double MAX_SPEED = 2.0;
    public static final double MIN_STRENGTH = 0.6;
    public static final double MAX_STRENGTH = 1.6;
    private static final double PIN_EPS = 1e-3;

    public FoodFactor clamped() {
        return new FoodFactor(Math.max(MIN_SPEED, Math.min(MAX_SPEED, speed)),
                Math.max(MIN_STRENGTH, Math.min(MAX_STRENGTH, strength)));
    }

    /** True when speed or strength sits within 1e-3 of one of its own bounds. */
    public boolean pinned() {
        return near(speed, MIN_SPEED) || near(speed, MAX_SPEED)
                || near(strength, MIN_STRENGTH) || near(strength, MAX_STRENGTH);
    }

    private static boolean near(double v, double bound) {
        return Math.abs(v - bound) <= PIN_EPS;
    }
}
