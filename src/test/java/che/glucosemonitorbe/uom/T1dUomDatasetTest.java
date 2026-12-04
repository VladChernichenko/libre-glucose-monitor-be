package che.glucosemonitorbe.uom;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class T1dUomDatasetTest {

    @Test
    void aQuotedMealTagKeepsItsCommaAndTheMacrosStayInPlace() {
        assertThat(T1dUomDataset.splitCsvLine("22/10/2023 08:00,Breakfast,\"Tea, coffe & breakfast 1\",31,5,3,1"))
                .containsExactly("22/10/2023 08:00", "Breakfast", "Tea, coffe & breakfast 1", "31", "5", "3", "1");
    }

    @Test
    void doubledQuotesAreOneQuoteAndEmptyFieldsAreKept() {
        assertThat(T1dUomDataset.splitCsvLine("a,\"say \"\"hi\"\"\",,"))
                .containsExactly("a", "say \"hi\"", "", "");
        assertThat(T1dUomDataset.splitCsvLine("1,2,3")).containsExactly("1", "2", "3");
    }
}
