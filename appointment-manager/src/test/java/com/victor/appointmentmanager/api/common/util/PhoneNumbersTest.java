package com.victor.appointmentmanager.api.common.util;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;

class PhoneNumbersTest {

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "+595 981 123-456  | America/Asuncion               | 595981123456",
            "0981 123456       | America/Asuncion               | 595981123456",
            "00595981123456    | America/Asuncion               | 595981123456",
            "5950981123456     | America/Asuncion               | 595981123456",
            "021 123456        | America/Asuncion               | 021123456",
            "0981 123456       | America/Argentina/Buenos_Aires | 0981123456",
            "+54 9 11 2345-6789| America/Argentina/Buenos_Aires | 5491123456789",
            "interno 12        | America/Asuncion               | interno 12"})
    void normalizesToTheSingleStoredFormat(String phone, String timezone, String expected) {
        assertThat(PhoneNumbers.normalize(phone, timezone)).isEqualTo(expected);
    }

    @Test
    void textThatIsNotAPhoneHasNoEquivalents() {
        assertThat(PhoneNumbers.equivalents("interno 12")).isEmpty();
        assertThat(PhoneNumbers.paraguayanEquivalents("021 123456")).isEmpty();
    }

}
