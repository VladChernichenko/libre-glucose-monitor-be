package che.glucosemonitorbe.service.nutrition;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

class LabelReaderTest {

    private static StatedNutrition read(String json) throws Exception {
        return LabelReader.read(new ObjectMapper().readTree(json));
    }

    @Test
    void takesTheProductsOwnColumnNotTheDrinkWithMilk() throws Exception {
        StatedNutrition s = read("""
                {"columns":[
                 {"basisGrams":25,"prepared":true,"kcal":160,"carbs":23,"protein":11,"fat":1.5,"fiber":3.5},
                 {"basisGrams":25,"kcal":90,"carbs":13,"protein":5,"fat":0.5,"fiber":3.5}]}""");
        assertEquals(13.0, s.carbs());
        assertEquals(25.0, s.basisGrams());
    }

    @Test
    void prefersTheServingWhenTwoColumnsAgree() throws Exception {
        StatedNutrition s = read("""
                {"columns":[
                 {"basisGrams":100,"kcal":374,"carbs":5,"protein":33,"fat":15,"fiber":24.6},
                 {"basisGrams":50,"kcal":187,"carbs":2.5,"protein":16.5,"fat":7.5,"fiber":12.3}]}""");
        assertEquals(50.0, s.basisGrams());
    }

    @Test
    void rejectsNumbersThatDoNotAddUpToTheCalories() throws Exception {
        assertSame(StatedNutrition.UNREADABLE, read("""
                {"columns":[{"basisGrams":100,"kcal":360,"carbs":0,"protein":8,"fat":0,"fiber":0}]}"""));
    }

    @Test
    void rejectsColumnsThatContradictEachOther() throws Exception {
        assertSame(StatedNutrition.UNREADABLE, read("""
                {"columns":[
                 {"basisGrams":100,"kcal":90,"carbs":13,"protein":5,"fat":0.5,"fiber":3.5},
                 {"basisGrams":25,"kcal":90,"carbs":13,"protein":5,"fat":0.5,"fiber":3.5}]}"""));
    }

    @Test
    void rejectsAColumnWithoutItsWeightOrCalories() throws Exception {
        assertSame(StatedNutrition.UNREADABLE, read("""
                {"columns":[{"kcal":90,"carbs":13,"protein":5,"fat":0.5}]}"""));
        assertSame(StatedNutrition.UNREADABLE, read("""
                {"columns":[{"basisGrams":25,"carbs":13,"protein":5,"fat":0.5}]}"""));
        assertSame(StatedNutrition.UNREADABLE, read("""
                {"columns":[{"basisGrams":10,"kcal":90,"carbs":13,"protein":5,"fat":0.5}]}"""));
    }
}
