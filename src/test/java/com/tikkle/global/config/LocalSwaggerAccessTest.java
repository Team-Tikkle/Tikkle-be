package com.tikkle.global.config;

import com.tikkle.support.IntegrationTest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.ActiveProfiles;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 로컬 프로필에서는 API 문서를 인증 없이 열고, 문서의 문의 연락처가 서비스 메일인지 확인합니다.
 * 테스트 설정(DB·외부 키 대체값)이 로컬 설정보다 앞서도록 test 프로필을 뒤에 둡니다.
 */
@ActiveProfiles(value = {"local", "test"}, inheritProfiles = false)
class LocalSwaggerAccessTest extends IntegrationTest {

    @Test
    @DisplayName("로컬 프로필에서는 API 문서를 인증 없이 열고 문의 연락처는 서비스 메일이다")
    void apiDocsAreOpenInLocalWithServiceContact() throws Exception {
        mockMvc.perform(get("/v3/api-docs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.info.contact.email").value("support@tikkle.xyz"));
        mockMvc.perform(get("/swagger-ui/index.html"))
                .andExpect(status().isOk());
    }
}
