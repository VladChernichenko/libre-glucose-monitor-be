package che.glucosemonitorbe.service.nutrition;

/** The line a meal card shows so a wrong read is visible: the numbers and the weight they are for. */
final class LabelNote {

    private LabelNote() {}

    static String of(StatedNutrition stated, FoodCatalog.Match m) {
        boolean read = stated != null && stated != StatedNutrition.UNREADABLE && stated.basisGrams() != null;
        double basis = read ? stated.basisGrams() : m.typicalServingG() > 0 ? m.typicalServingG() : 100;
        double k = basis / 100.0;
        return "%s, per %s g: carbs %s g, protein %s g, fat %s g, fibre %s g".formatted(
                read ? "From the label" : "Saved product", number(basis), number(m.carbs100g() * k),
                number(m.protein100g() * k), number(m.fat100g() * k), number(m.fiber100g() * k));
    }

    private static String number(double v) {
        double r = Math.round(v * 10) / 10.0;
        return r == Math.rint(r) ? String.valueOf((long) r) : String.valueOf(r);
    }
}
