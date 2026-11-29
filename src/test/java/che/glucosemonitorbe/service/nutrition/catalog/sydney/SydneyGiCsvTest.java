package che.glucosemonitorbe.service.nutrition.catalog.sydney;

import org.junit.jupiter.api.Test;

import java.io.StringReader;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SydneyGiCsvTest {

    @Test
    void parsesExcelStyleCsv() {
        String csv = "\uFEFFFood ID;Food Name;GI;Country\r\n7;\"Rice, white, boiled\";73;Australia\r\n";
        var result = SydneyGiCsv.parse(new StringReader(csv));
        assertThat(result.rejected()).isEmpty();
        assertThat(result.rows()).singleElement().satisfies(r -> {
            assertThat(r.foodId()).isEqualTo("7");
            assertThat(r.name()).isEqualTo("Rice, white, boiled");
            assertThat(r.gi()).isEqualTo(73.0);
            assertThat(r.country()).isEqualTo("Australia");
        });
    }

    @Test
    void rejectsOutOfRangeGi() {
        String csv = "name,gi\nA,0\nB,n/a\nC,50\n";
        var result = SydneyGiCsv.parse(new StringReader(csv));
        assertThat(result.rows()).extracting(SydneyGiRow::name).containsExactly("C");
        assertThat(result.rejected()).hasSize(2);
        assertThat(result.rejected().get(0)).contains("line 2");
        assertThat(result.rejected().get(1)).contains("line 3");
        assertThat(result.rows().get(0).foodId()).hasSize(12);
    }

    @Test
    void breadReferenceIsConvertedToGlucoseScale() {
        String csv = "name,gi,reference\nOats,100,White bread\nRice,140,Bread (2h)\n";
        var result = SydneyGiCsv.parse(new StringReader(csv));
        assertThat(result.rejected()).isEmpty();
        assertThat(result.rows()).extracting(SydneyGiRow::gi).containsExactly(70.0, 98.0);
        assertThat(result.rows().get(0).reference()).isEqualTo("White bread");
    }

    @Test
    void glucoseReferenceIsKeptAsIs() {
        String csv = "name,gi,reference\nOats,55,Glucose (2h)\n";
        var result = SydneyGiCsv.parse(new StringReader(csv));
        assertThat(result.rows()).extracting(SydneyGiRow::gi).containsExactly(55.0);
        assertThat(result.warnings()).isEmpty();
    }

    @Test
    void missingReferenceIsAssumedGlucoseWithWarning() {
        String csv = "name,gi,reference\nOats,55,\n";
        var result = SydneyGiCsv.parse(new StringReader(csv));
        assertThat(result.rows()).extracting(SydneyGiRow::gi).containsExactly(55.0);
        assertThat(result.warnings()).singleElement().asString().contains("line 2").contains("glucose");
    }

    @Test
    void missingReferenceColumnIsAssumedGlucoseWithOneWarning() {
        String csv = "name,gi\nOats,55\nRice,72\n";
        var result = SydneyGiCsv.parse(new StringReader(csv));
        assertThat(result.rows()).extracting(SydneyGiRow::gi).containsExactly(55.0, 72.0);
        assertThat(result.warnings()).singleElement().asString().contains("reference");
    }

    @Test
    void unknownReferenceIsRejected() {
        String csv = "name,gi,reference\nOats,55,Sucrose\n";
        var result = SydneyGiCsv.parse(new StringReader(csv));
        assertThat(result.rows()).isEmpty();
        assertThat(result.rejected()).singleElement().asString().contains("line 2").contains("Sucrose");
    }

    @Test
    void missingGiColumnFails() {
        assertThatThrownBy(() -> SydneyGiCsv.parse(new StringReader("name,country\nA,x\n")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("gi");
    }
}
