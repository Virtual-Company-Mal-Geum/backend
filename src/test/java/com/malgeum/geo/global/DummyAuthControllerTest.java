package com.malgeum.geo.global;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.mapping.JpaMetamodelMappingContext;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import com.malgeum.geo.global.auth.JwtTokenProvider;
import com.malgeum.geo.global.auth.OAuth2LoginSuccessHandler;
import com.malgeum.geo.global.config.SecurityConfig;
import com.malgeum.geo.global.filter.JwtAuthenticationFilter;
import com.malgeum.geo.service.CustomOAuth2UserService;

import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import java.util.List;

//JWT 및 SecurityConfig Mock 테스트
@WebMvcTest(controllers = DummyAuthController.class, properties = {
        "app.frontend-base-url=http://localhost:3000",
        "spring.security.oauth2.client.registration.google.client-id=test-client",
        "spring.security.oauth2.client.registration.google.client-secret=test-secret",
        "spring.security.oauth2.client.registration.google.redirect-uri={baseUrl}/login/oauth2/code/{registrationId}"
})
@Import({ SecurityConfig.class, JwtAuthenticationFilter.class })
public class DummyAuthControllerTest {
    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private JpaMetamodelMappingContext mockJpaMetamodelMappingContext;

    @MockitoBean
    private JwtTokenProvider jwtTokenProvider;

    @MockitoBean
    private OAuth2LoginSuccessHandler oAuth2LoginSuccessHandler;

    @MockitoBean
    private CustomOAuth2UserService customOAuth2UserService;

    @Test
    @DisplayName("JWT 토큰 없이 보안 API에 접근하면 401 응답을 받는다.")
    void accessSecuredApiWithoutToken_ShouldFail() throws Exception {
        // given: 텅 빈 헤더 (토큰 없음)

        // when & then: 가짜 Postman으로 GET 요청을 날리고 결과를 검증합니다.
        mockMvc.perform(get("/api/v1/auth/secured"))
                .andExpect(status().isUnauthorized()); // 401 코드가 떨어지는지 기대(Expect)함
    }

    @Test
    @DisplayName("인증 없이 더미 로그인 API에 접근하면 토큰을 발급하지 않는다.")
    void dummyLoginWithoutAuthentication_ShouldFail() throws Exception {
        mockMvc.perform(post("/api/v1/auth/dummy-login"))
                .andExpect(status().isUnauthorized());

        verifyNoInteractions(jwtTokenProvider);
    }

    @Test
    @DisplayName("유효한 JWT 토큰을 헤더에 넣으면 보안 API 통과에 성공해야 한다.")
    void accessSecuredApiWithValidToken_ShouldSucceed() throws Exception {
        // given: 가짜 토큰을 준비하고, 필터가 이 토큰을 검증할 때 무조건 '통과(true)'시키도록 조작합니다.
        String validToken = "valid-fake-token";
        given(jwtTokenProvider.validateToken(validToken)).willReturn(true);
        // 토큰에서 아이디를 꺼낼 때는 "1"를 반환하도록 조작합니다.
        given(jwtTokenProvider.getAuthentication(validToken))
                .willReturn(new UsernamePasswordAuthenticationToken("1", "", List.of()));

        // when & then: 헤더에 토큰을 싣고 요청을 쏩니다!
        mockMvc.perform(get("/api/v1/auth/secured")
                .header("Authorization", "Bearer " + validToken))
                .andExpect(status().isOk())
                .andExpect(content().string("JWT 필터 통과 성공! 환영합니다, 고객사 ID: 1"));
    }
}
