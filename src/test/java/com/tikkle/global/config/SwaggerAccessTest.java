package com.tikkle.global.config;

import com.tikkle.support.IntegrationTest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * API 문서(Swagger UI·OpenAPI) 경로는 로컬 프로필에서만 인증 없이 열리는지 확인합니다.
 * 운영에서는 문서 자체를 꺼 두므로, 인증 없이 열리는 경로 목록에도 남기지 않습니다.
 */
class SwaggerAccessTest extends IntegrationTest {

    @Test
    @DisplayName("로컬이 아닌 프로필에서는 API 문서 경로가 인증 없이 열리지 않는다")
    void apiDocsRequireAuthenticationOutsideLocal() throws Exception {
        mockMvc.perform(get("/v3/api-docs"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/swagger-ui/index.html"))
                .andExpect(status().isUnauthorized());
    }
}
