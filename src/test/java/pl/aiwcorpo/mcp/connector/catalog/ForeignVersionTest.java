package pl.aiwcorpo.mcp.connector.catalog;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

class ForeignVersionTest {

    @ParameterizedTest
    @ValueSource(strings = {"2.3.28", "0.0.1", "10.20.30", "1.0.0-rc.1", "1.0.0+build.5", "1.0.0-beta+exp.sha.5114f85"})
    void aSemVerIsKeptAsItIs(String reported) {
        assertThat(ForeignVersion.of(reported)).isEqualTo(reported);
    }

    @ParameterizedTest
    @CsvSource({"v2.3.28,2.3.28", "V1.0.0,1.0.0", "'  2.3.28  ',2.3.28"})
    void aLeadingVAndSpacesAreDropped(String reported, String expected) {
        assertThat(ForeignVersion.of(reported)).isEqualTo(expected);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"   ", "\t"})
    void nothingReportedIsZeroZeroZero(String reported) {
        assertThat(ForeignVersion.of(reported)).isEqualTo("0.0.0");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "1.2|0.0.0+1.2",
            "1|0.0.0+1",
            "2024.11.05|0.0.0+2024.11.05",
            "01.2.3|0.0.0+01.2.3",
            "latest|0.0.0+latest",
            "1.0 beta/2|0.0.0+1.0-beta-2"})
    void whatIsNoSemVerKeepsItsTextAsBuildMetadata(String reported, String expected) {
        assertThat(ForeignVersion.of(reported)).isEqualTo(expected);
    }

    @Test
    void theTextOfBuildMetadataIsCutAndStaysInItsCharacterSet() {
        String made = ForeignVersion.of("é中<script>".repeat(20));

        assertThat(made).startsWith("0.0.0+").hasSizeLessThanOrEqualTo("0.0.0+".length() + 32).matches("^[0-9A-Za-z.+-]+$");
    }

    @Test
    void everyResultMatchesTheSemVerOfTheContract() {
        String semver = "^(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)(-[0-9A-Za-z.-]+)?(\\+[0-9A-Za-z.-]+)?$";
        for (String reported : new String[] {null, "", "2.3.28", "v1.0.0", "1.2", "latest", "\u00e9\u00e9", "1.0.0-", "..", "-", "1.0.0+"}) {
            assertThat(ForeignVersion.of(reported)).as("reported " + reported).matches(semver);
        }
    }
}
