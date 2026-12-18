package com.malgeum.geo.global.security;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 스크래퍼가 접속할 URL이 외부 공개 웹 주소인지 검사한다(SSRF·로컬 파일 접근 차단)
 * <p>
 * - http/https 형태만 허용 (file://, ftp://, chrome:// 등 차단)<br>
 * - userinfo(user@host) 포함 URL 차단<br>
 * - 호스트의 DNS 해석 결과 중 하나라도 루프백/사설/링크로컬/CGNAT(100.64.0.0/10)/예약 대역이면 차단<br>
 * <p>
 * 리다이렉트 및 Playwright 하위 요청마다 다시 호출해야 의미가 있다. 검사 후 실제 접속 시 DNS를 다시 해석하므로
 * DNS rebinding(TOCTOU)까지는 막지 못한다. 그 부분은 크롤러를 네트워크 격리 인프라로 해결필요.
 */
public class UrlSafetyValidator {
    @FunctionalInterface
    public interface HostResolver {
        InetAddress[] resolve(String host) throws UnknownHostException;
    }

    private static final Set<String> ALLOWED_SCHEMES = Set.of("http", "https");
    // 16진수(0x...)나 10진수 숫자가 마침표(.)로 이어진 버전,주소,식별자 형태의 숫자열을 매칭하려는 정규표현식
    private static final Pattern NUMERIC_HOST = Pattern.compile("(?i)(0x[0-9a-f]*|[0-9]+)(\\.(0x[0-9a-f]*|[0-9]+))*\\.?");
    // IPv4 주소(0.0.0.0~255.255.255.255)를 매칭하기 위한 정규표현식
    private static final Pattern CANONICAL_IPV4 = Pattern.compile("((25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)\\.){3}(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)");

    private final HostResolver resolver;
    private final boolean allowLoopback;

    public UrlSafetyValidator() {
        // this(host -> InetAddress.getAllByName(host),false)와 동일.
        this(InetAddress::getAllByName, false);
    }

    /**
     * @param allowLoopback 테스트 전용. 로컬 테스트 서버(localhost)만 허용하며 운영 코드에서는 false 기입 필수.
     */
    public UrlSafetyValidator(HostResolver resolver, boolean allowLoopback) {
        this.resolver = resolver;
        this.allowLoopback = allowLoopback;
    }

    /**
     * 형식 검사 + DNS 해석 결과 검사. 스크래핑 직전과 리다이렉트 및 하위 요청마다 호출한다.
     */
    public URI validate(String rawUrl) {
        URI uri = parseAndCheckFormat(rawUrl);
        String host = stripBrackets(uri.getHost());

        InetAddress[] addresses;
        try {
            addresses = resolver.resolve(host);
            if (addresses == null || addresses.length == 0) {
                throw new UnknownHostException("입력된 호스트 값이 비어있습니다(널 혹은 빈 문자열): " + host);
            }
        } catch (UnknownHostException e) {
            throw new UnsafeUrlException("호스트를 찾을 수 없습니다: " + host);
        }
        for (InetAddress address : addresses) {
            if (allowLoopback && address.isLoopbackAddress()) {
                continue;
            }
            if (isBlockedAddress(address)) {
                throw new UnsafeUrlException("내부망 주소로는 분석을 요청할 수 없습니다: " + host);
            }
        }
        return uri;
    }

    /**
     * DNS 조회 없이 할 수 있는 검사만 한다. 주문 접수 단계에서 명백히 잘못된 URL을 빨리 거절하는 용도이며,
     * 최종 차단은 스크래핑 시점의 {@link #validate(String)}가 담당한다.
     */
    public static URI validateFormat(String rawUrl) {
        URI uri = parseAndCheckFormat(rawUrl);
        String host = stripBrackets(uri.getHost()).toLowerCase(Locale.ROOT);
        if (host.equals("localhost") || host.endsWith(".localhost")) {
            throw new UnsafeUrlException("내부망 주소로는 분석을 요청할 수 없습니다: " + host);
        }
        if (looksLikeIpLiteral(host)) {
            try {
                // IP 리터럴은 getByName이 DNS 조회 없이 바로 변환한다. (e.g user@[IPv6:2001:db8::1])
                if (isBlockedAddress(InetAddress.getByName(host))) {
                    throw new UnsafeUrlException("내부망 주소로는 분석을 요청할 수 없습니다: " + host);
                }
            } catch (UnknownHostException e) {
                throw new UnsafeUrlException("올바르지 않은 URL입니다.");
            }
        }
        return uri;
    }

    private static URI parseAndCheckFormat(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new UnsafeUrlException("URL이 비어 있습니다.");
        }
        URI uri;
        try {
            uri = new URI(rawUrl.strip());
        } catch (URISyntaxException e) {
            throw new UnsafeUrlException("올바르지 않은 URL입니다.");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!ALLOWED_SCHEMES.contains(scheme)) {
            throw new UnsafeUrlException("http/https URL만 분석할 수 있습니다.");
        }
        if (uri.getRawUserInfo() != null) {
            throw new UnsafeUrlException("사용자 정보(user@host)가 포함된 URL은 허용되지 않습니다.");
        }
        if (uri.getHost() == null || uri.getHost().isBlank()) {
            throw new UnsafeUrlException("URL에서 호스트를 찾을 수 없습니다.");
        }
        // 0177.0.0.1(8진수), 0x7f.1(16진수), 127.1(축약) 같은 표기는 Java와 브라우저가 서로 다르게 해석하므로 거절한다.
        String host = uri.getHost();
        if (NUMERIC_HOST.matcher(host).matches() && !CANONICAL_IPV4.matcher(host).matches()) {
            throw new UnsafeUrlException("표준 형식이 아닌 IP 주소입니다: " + host);
        }
        return uri;
    }

    static boolean isBlockedAddress(InetAddress address) {
        if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()
                || address.isSiteLocalAddress() || address.isMulticastAddress()) {
            return true;
        }
        byte[] b = address.getAddress();
        if (address instanceof Inet4Address) {
            return isBlockedIpv4(b);
        }
        if (address instanceof Inet6Address) {
            return isBlockedIpv6(b);
        }
        return true;
    }

    private static boolean isBlockedIpv4(byte[] b) {
        int o1 = b[0] & 0xff;
        int o2 = b[1] & 0xff;
        int o3 = b[2] & 0xff;
        return o1 == 0                                      // 0.0.0.0/8 "this network"
                || o1 == 10 || o1 == 127                    // 사설, 루프백 (isSiteLocal/isLoopback과 중복이지만 명시)
                || (o1 == 100 && (o2 & 0xc0) == 64)         // 100.64.0.0/10 CGNAT (Tailscale 대역)
                || (o1 == 169 && o2 == 254)                 // 링크로컬, 클라우드 메타데이터(169.254.169.254)
                || (o1 == 172 && (o2 & 0xf0) == 16)         // 172.16.0.0/12
                || (o1 == 192 && o2 == 168)                 // 192.168.0.0/16
                || (o1 == 192 && o2 == 0 && o3 == 0)        // 192.0.0.0/24 IETF 프로토콜 할당
                || (o1 == 192 && o2 == 0 && o3 == 2)        // 192.0.2.0/24 문서용
                || (o1 == 198 && (o2 & 0xfe) == 18)         // 198.18.0.0/15 벤치마크
                || (o1 == 198 && o2 == 51 && o3 == 100)     // 198.51.100.0/24 문서용
                || (o1 == 203 && o2 == 0 && o3 == 113)      // 203.0.113.0/24 문서용
                || o1 >= 224;                               // 멀티캐스트, 240.0.0.0/4 예약, 브로드캐스트
    }

    private static boolean isBlockedIpv6(byte[] b) {
        int first = b[0] & 0xff;
        if ((first & 0xfe) == 0xfc) {                       // fc00::/7 ULA
            return true;
        }
        if (first == 0x20 && b[1] == 0x01 && (b[2] & 0xff) == 0x0d && (b[3] & 0xff) == 0xb8) {
            return true;                                    // 2001:db8::/32 문서용
        }
        // IPv4를 품은 IPv6 주소는 안쪽 IPv4로 다시 판단한다.
        if (isAllZero(b, 0, 12)) {                          // ::a.b.c.d (IPv4-compatible)
            return isBlockedIpv4(Arrays.copyOfRange(b, 12, 16));
        }
        if (isAllZero(b, 0, 10) && (b[10] & 0xff) == 0xff && (b[11] & 0xff) == 0xff) {
            return isBlockedIpv4(Arrays.copyOfRange(b, 12, 16)); // ::ffff:a.b.c.d
        }
        if (first == 0x00 && (b[1] & 0xff) == 0x64 && (b[2] & 0xff) == 0xff && (b[3] & 0xff) == 0x9b
                && isAllZero(b, 4, 12)) {
            return isBlockedIpv4(Arrays.copyOfRange(b, 12, 16)); // 64:ff9b::/96 NAT64
        }
        if (first == 0x20 && (b[1] & 0xff) == 0x02) {
            return isBlockedIpv4(Arrays.copyOfRange(b, 2, 6));   // 2002::/16 6to4
        }
        return false;
    }

    private static boolean isAllZero(byte[] b, int from, int to) {
        for (int i = from; i < to; i++) {
            if (b[i] != 0) {
                return false;
            }
        }
        return true;
    }

    /**
     * DNS 해석 없이 호스트 문자열만 보고 IP 리터럴처럼 보이는지 판단한다. (e.g http://2001:db8::1)
     */
    private static boolean looksLikeIpLiteral(String host) {
        return host.contains(":") || host.matches("[0-9.]+");
    }

    /**
     * IPv6의 경우엔 주소가 대괄호로 감싸져있을 수 있으므로 제거한다. (e.g http://[2001:db8::1])
     */
    private static String stripBrackets(String host) {
        if (host != null && host.startsWith("[") && host.endsWith("]")) {
            return host.substring(1, host.length() - 1);
        }
        return host;
    }
}
