package com.helio.goldenrecord;

import static org.assertj.core.api.Assertions.assertThat;

import com.helio.goldenrecord.match.NameMatcher;
import com.helio.goldenrecord.match.NameMatcher.Result;
import com.helio.goldenrecord.match.Normalizer;
import com.helio.goldenrecord.match.Normalizer.Consent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

class MatchingRulesTest {
    private final NameMatcher names;

    MatchingRulesTest() throws Exception {
        names = new NameMatcher();
    }

    @ParameterizedTest
    @CsvSource({
        "William,WILLIAM,COMPATIBLE", "Bill,William,COMPATIBLE", "Stan,Stanley,COMPATIBLE",
        "Peggy,Margaret,COMPATIBLE", "W,William,DOUBTFUL", "Willaim,William,DOUBTFUL",
        "Tina,Gina,DOUBTFUL", "Chris,Christina,DOUBTFUL", "John,James,DIFFERENT", "Hiroshi,Guadalupe,DIFFERENT"
    })
    void comparesFirstNames(String a, String b, Result expected) {
        assertThat(names.compare(a, b)).isEqualTo(expected);
        assertThat(names.compare(b, a)).isEqualTo(expected);
    }

    @ParameterizedTest
    @ValueSource(strings = {"Y", "yes", "TRUE", "1", " Yes "})
    void recognisesOptOut(String raw) {
        assertThat(Normalizer.consent(raw)).isEqualTo(Consent.OPTED_OUT);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", " ", "maybe", "null", "2"})
    void missingOrOddConsentIsUnknown(String raw) {
        assertThat(Normalizer.consent(raw)).isEqualTo(Consent.UNKNOWN);
    }

    @Test
    void onlyPlausiblePhonesAreValid() {
        assertThat(Normalizer.phone("(216) 555-0147").digits()).isEqualTo("2165550147");
        assertThat(Normalizer.phone("+1 216-555-0147").digits()).isEqualTo("2165550147");
        assertThat(Normalizer.phone("").status()).isEqualTo("MISSING");
        assertThat(Normalizer.phone("N/A").status()).isEqualTo("MISSING");
        for (String bad : new String[] {"5550100", "(216) 555-01", "000-000-0000"}) {
            assertThat(Normalizer.phone(bad).status()).isEqualTo("INVALID");
        }
    }

    @Test
    void keysIgnoreAccentsAndPunctuation() {
        assertThat(Normalizer.key("Engström K.")).isEqualTo(Normalizer.key("engstrom k"));
    }
}
