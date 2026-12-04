package che.glucosemonitorbe.uom;

import che.glucosemonitorbe.dto.UserSettingsDTO;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;

class T1dUomDatasetTest {

    @Test
    void aQuotedMealTagKeepsItsCommaAndTheMacrosStayInPlace() {
        assertThat(T1dUomDataset.splitCsvLine("22/10/2023 08:00,Breakfast,\"Tea, coffe & breakfast 1\",31,5,3,1"))
                .containsExactly("22/10/2023 08:00", "Breakfast", "Tea, coffe & breakfast 1", "31", "5", "3", "1");
    }

    /**
     * The replays must size meals the way production does: by the meal window's carb ratio at the base ISF
     * ({@code mealWindowFactor}). Without settings every meal entered at the neutral magnitude and the twin's
     * meal scale had to stand in for the carb ratio, pinning at its 0.5 floor.
     */
    @Test
    void personalSettingsSizeEveryWindowsMealsByTheSubjectsCarbRatioAtTheModelIsf() {
        T1dUomDataset.Profile p = new T1dUomDataset.Profile("MDI", 30, 90, 120, 20, 15, 35,
                10.7, 20, 9.0, 11.0, 12.0, 3.56, 1.78, 51, true);

        UserSettingsDTO s = T1dUomCalibrationValidationTest.personalSettings(p);

        for (int hour : new int[]{7, 13, 19, 2}) {
            LocalDateTime t = LocalDateTime.of(2023, 10, 22, hour, 30);
            assertThat(s.getWindowGramsPerUnit(t)).as("g/U at %02d:30", hour).isEqualTo(10.7);
            assertThat(s.getWindowIsf(t)).as("ISF at %02d:30", hour)
                    .isEqualTo(T1dUomCalibrationValidationTest.personalParams(p).isf());
        }
    }

    @Test
    void doubledQuotesAreOneQuoteAndEmptyFieldsAreKept() {
        assertThat(T1dUomDataset.splitCsvLine("a,\"say \"\"hi\"\"\",,"))
                .containsExactly("a", "say \"hi\"", "", "");
        assertThat(T1dUomDataset.splitCsvLine("1,2,3")).containsExactly("1", "2", "3");
    }
}
