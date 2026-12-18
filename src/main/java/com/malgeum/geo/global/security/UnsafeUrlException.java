package com.malgeum.geo.global.security;

/**
 * 스크래핑 대상으로 허용되지 않는 URL(비 http/https 스킴, 내부망·루프백 등으로 해석되는 호스트)일 때 던진다.
 * 사용자 입력 문제라 재시도해도 결과가 같으므로 오류에 의한 분석 자동 재시도는 하지 않는다.
 */
public class UnsafeUrlException extends RuntimeException {
    public UnsafeUrlException(String message) {
        super(message);
    }
}
