package com.victor.appointmentmanager.api.modules.whatsapp.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HexFormat;

import static org.assertj.core.api.Assertions.assertThat;

@ExtendWith(OutputCaptureExtension.class)
class YCloudSignatureValidatorTest {

    private static final String SECRET = "whsec_dummy_for_tests";
    private static final long NOW = 1_800_000_000L;
    private static final byte[] BODY = "{\"id\":\"evt_1\", \"texto\":\"reservá  mañana\"}"
            .getBytes(StandardCharsets.UTF_8);

    private final YCloudSignatureValidator validator = validatorWithSecret(SECRET);

    private static YCloudSignatureValidator validatorWithSecret(String secret) {
        YCloudProperties properties = new YCloudProperties();
        properties.setWebhookSecret(secret);
        return new YCloudSignatureValidator(properties, Clock.fixed(Instant.ofEpochSecond(NOW), ZoneOffset.UTC));
    }

    private static String hmac(String secret, long timestamp, byte[] body) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        mac.update((timestamp + ".").getBytes(StandardCharsets.UTF_8));
        return HexFormat.of().formatHex(mac.doFinal(body));
    }

    private static String header(long timestamp) throws Exception {
        return "t=" + timestamp + ",s=" + hmac(SECRET, timestamp, BODY);
    }

    @Test
    void acceptsAValidSignature() throws Exception {
        assertThat(validator.isValid(BODY, header(NOW))).isTrue();
    }

    /** Vector calculado fuera de este código: fija el formato "t.cuerpo" y la codificación hexadecimal. */
    @Test
    void matchesAnIndependentlyComputedVector() {
        YCloudProperties properties = new YCloudProperties();
        properties.setWebhookSecret("key");
        YCloudSignatureValidator fixed = new YCloudSignatureValidator(properties,
                Clock.fixed(Instant.ofEpochSecond(1), ZoneOffset.UTC));

        assertThat(fixed.isValid("{}".getBytes(StandardCharsets.UTF_8),
                "t=1,s=" + VECTOR)).isTrue();
    }

    // printf '1.{}' | openssl dgst -sha256 -hmac key
    private static final String VECTOR = "1ba6b8171186efc613e8bcc0cbdab2748f24984d7c5a84faa2637afa0e40d224";

    @Test
    void acceptsUppercaseHex() throws Exception {
        assertThat(validator.isValid(BODY, "t=" + NOW + ",s=" + hmac(SECRET, NOW, BODY).toUpperCase())).isTrue();
    }

    @Test
    void rejectsASignatureMadeWithAnotherSecret() throws Exception {
        assertThat(validator.isValid(BODY, "t=" + NOW + ",s=" + hmac("otro", NOW, BODY))).isFalse();
    }

    @Test
    void rejectsAModifiedBodyEvenIfOnlyTheWhitespaceChanged() throws Exception {
        byte[] reformatted = "{\"id\":\"evt_1\",\"texto\":\"reservá  mañana\"}".getBytes(StandardCharsets.UTF_8);

        assertThat(validator.isValid(reformatted, header(NOW))).isFalse();
    }

    @Test
    void rejectsAChangedTimestamp() throws Exception {
        assertThat(validator.isValid(BODY, "t=" + (NOW - 1) + ",s=" + hmac(SECRET, NOW, BODY))).isFalse();
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"basura", "t=1800000000", "s=abc", "t=abc,s=def", "t=1800000000,s=",
            "t=1800000000,s=1234", "t=,s=,", "t=999999999999999999999,s=00"})
    void rejectsMissingOrMalformedHeaders(String header) {
        assertThat(validator.isValid(BODY, header)).isFalse();
    }

    @Test
    void rejectsAMissingBody() throws Exception {
        assertThat(validator.isValid(null, header(NOW))).isFalse();
    }

    @ParameterizedTest
    @CsvSource({
            "0, true",
            "-19800, true",
            "-21600, true",
            "-21601, false",
            "-864000, false",
            "300, true",
            "301, false"
    })
    void enforcesTheTimeWindow(long offsetSeconds, boolean expected) throws Exception {
        assertThat(validator.isValid(BODY, header(NOW + offsetSeconds))).isEqualTo(expected);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = "   ")
    void rejectsEverythingWhenTheSecretIsNotConfigured(String secret) throws Exception {
        assertThat(validatorWithSecret(secret).isValid(BODY, header(NOW))).isFalse();
    }

    @Test
    void neverLogsTheSecretOrTheBody(CapturedOutput output) throws Exception {
        validator.isValid(BODY, "t=" + NOW + ",s=" + hmac("otro", NOW, BODY));
        validator.isValid(BODY, header(NOW - 864_000));

        assertThat(output).contains("rechazado").doesNotContain(SECRET).doesNotContain("reservá");
    }

}
