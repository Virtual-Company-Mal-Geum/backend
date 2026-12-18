package com.malgeum.geo.global.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.InetAddress;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class UrlSafetyValidatorTest {

    /** 모든 호스트를 주어진 IP로 해석하는 가짜 DNS. 실제 네트워크 없이 검사한다. */
    private static UrlSafetyValidator resolvingTo(String ip) {
        return new UrlSafetyValidator(host -> new InetAddress[] { InetAddress.getByName(ip) }, false);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "file:///etc/passwd", "ftp://example.com/", "javascript:alert(1)", "chrome://settings",
            "data:text/html,hi", "example.com", "", "http://", "http://user:pw@example.com/",
            "http://0177.0.0.1/", "http://0x7f.0.0.1/", "http://127.1/", "http://2130706433/"
    })
    @DisplayName("http/https가 아니거나 형식이 이상한 URL은 거절한다.")
    void rejectsBadFormat(String url) {
        assertThatThrownBy(() -> resolvingTo("93.184.215.14").validate(url))
                .isInstanceOf(UnsafeUrlException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "127.0.0.1", "0.0.0.0", "10.1.2.3", "172.16.0.1", "172.31.255.255", "192.168.0.10",
            "169.254.169.254", "100.64.0.1", "100.127.255.254", "198.18.0.1", "224.0.0.1", "255.255.255.255",
            "::1", "::", "fe80::1", "fd00::1", "fc00::1", "::ffff:127.0.0.1", "64:ff9b::a00:1", "2002:a00:1::"
    })
    @DisplayName("공개 도메인이라도 DNS가 내부망·예약 대역으로 해석되면 거절한다.")
    void rejectsInternalResolution(String ip) {
        assertThatThrownBy(() -> resolvingTo(ip).validate("https://evil.example.com/"))
                .isInstanceOf(UnsafeUrlException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = { "93.184.215.14", "8.8.8.8", "100.63.255.255", "100.128.0.1", "172.32.0.1",
            "2606:4700:4700::1111" })
    @DisplayName("공개 IP로 해석되는 http/https URL은 통과한다.")
    void acceptsPublicResolution(String ip) {
        assertThat(resolvingTo(ip).validate("https://www.example.com/path?q=1")).isNotNull();
        assertThat(resolvingTo(ip).validate("HTTP://www.example.com")).isNotNull();
    }

    @Test
    @DisplayName("해석된 주소 중 하나라도 내부망이면 거절한다.")
    void rejectsWhenAnyResolvedAddressIsInternal() throws Exception {
        UrlSafetyValidator validator = new UrlSafetyValidator(host -> new InetAddress[] {
                InetAddress.getByName("93.184.215.14"), InetAddress.getByName("10.0.0.5") }, false);

        assertThatThrownBy(() -> validator.validate("https://example.com/"))
                .isInstanceOf(UnsafeUrlException.class);
    }

    @Test
    @DisplayName("테스트용 allowLoopback은 루프백만 열고 다른 내부망은 계속 막는다.")
    void allowLoopbackOnlyOpensLoopback() {
        UrlSafetyValidator loopbackOk = new UrlSafetyValidator(InetAddress::getAllByName, true);

        assertThat(loopbackOk.validate("http://127.0.0.1:8080/")).isNotNull();
        assertThatThrownBy(() -> loopbackOk.validate("http://10.0.0.1/"))
                .isInstanceOf(UnsafeUrlException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = { "file:///etc/passwd", "http://localhost/", "http://app.localhost/",
            "http://127.0.0.1/", "http://192.168.1.1/", "http://[::1]/", "http://100.64.1.1/" })
    @DisplayName("주문 접수용 validateFormat은 DNS 없이 판별 가능한 위험 URL을 거절한다.")
    void validateFormatRejectsObviousTargets(String url) {
        assertThatThrownBy(() -> UrlSafetyValidator.validateFormat(url))
                .isInstanceOf(UnsafeUrlException.class);
    }

    @Test
    @DisplayName("validateFormat은 일반 도메인을 DNS 조회 없이 통과시킨다.")
    void validateFormatAcceptsDomain() {
        assertThat(UrlSafetyValidator.validateFormat("https://biztoss.co.kr/")).isNotNull();
    }
}
