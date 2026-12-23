package com.tikkle.notification.service;

import com.google.firebase.messaging.BatchResponse;
import com.google.firebase.messaging.FirebaseMessaging;
import com.google.firebase.messaging.FirebaseMessagingException;
import com.google.firebase.messaging.MessagingErrorCode;
import com.google.firebase.messaging.MulticastMessage;
import com.google.firebase.messaging.SendResponse;
import com.tikkle.notification.entity.DeviceToken;
import com.tikkle.notification.entity.enums.NotificationType;
import com.tikkle.notification.repository.DeviceTokenRepository;
import com.tikkle.support.IntegrationTest;
import com.tikkle.user.entity.User;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;

/**
 * 더는 쓰이지 않는 기기 토큰을 발송 뒤에 지우는지 확인합니다. FCM 만 가짜로 바꾸고 DB 는 실제로 씁니다.
 */
class DeadTokenCleanupTest extends IntegrationTest {

    @Autowired
    private DeviceTokenRepository deviceTokenRepository;

    @Test
    @DisplayName("트랜잭션 밖에서 알림을 보내도 FCM이 무효라고 답한 토큰을 지운다")
    void deletesDeadTokenWithoutTransaction() throws Exception {
        User user = testData.createUser();
        deviceTokenRepository.save(DeviceToken.builder().user(user).fcmToken("dead-token").build());
        PushNotificationService service = new PushNotificationService(deviceTokenRepository, messagingAnsweringUnregistered());

        service.send(user.getId(), NotificationType.TRADE_SUCCESS, "비트코인 0.00007개를 매수했어요.", 1L);

        assertThat(deviceTokenRepository.findByFcmToken("dead-token")).isEmpty();
    }

    @SuppressWarnings("unchecked")
    private ObjectProvider<FirebaseMessaging> messagingAnsweringUnregistered() throws FirebaseMessagingException {
        FirebaseMessagingException unregistered = mock(FirebaseMessagingException.class);
        given(unregistered.getMessagingErrorCode()).willReturn(MessagingErrorCode.UNREGISTERED);
        SendResponse failed = mock(SendResponse.class);
        given(failed.isSuccessful()).willReturn(false);
        given(failed.getException()).willReturn(unregistered);
        BatchResponse response = mock(BatchResponse.class);
        given(response.getFailureCount()).willReturn(1);
        given(response.getResponses()).willReturn(List.of(failed));

        FirebaseMessaging messaging = mock(FirebaseMessaging.class);
        given(messaging.sendEachForMulticast(any(MulticastMessage.class))).willReturn(response);
        ObjectProvider<FirebaseMessaging> provider = mock(ObjectProvider.class);
        given(provider.getIfAvailable()).willReturn(messaging);
        return provider;
    }
}
