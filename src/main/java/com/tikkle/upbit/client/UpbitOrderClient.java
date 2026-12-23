package com.tikkle.upbit.client;

import com.tikkle.upbit.dto.response.UpbitOrderResponse;
import com.tikkle.upbit.exception.UpbitInvalidKeyException;
import com.tikkle.upbit.exception.UpbitOrderCancelFailedException;
import com.tikkle.upbit.exception.UpbitOrderFailedException;
import com.tikkle.upbit.exception.UpbitOrderInquiryFailedException;
import com.tikkle.upbit.exception.UpbitOrderUnconfirmedException;
import com.tikkle.upbit.util.UpbitAuthUtil;
import com.tikkle.upbit.util.UpbitErrorUtil;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.util.StreamUtils;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 업비트 주문 관련 API를 호출하는 외부 연동 클라이언트입니다.
 * 시장가 매수 주문 요청과 개별 주문 상세 내역 조회를 수행합니다.
 */
@Slf4j
@Component
public class UpbitOrderClient {
    private static final String MARKET_OFFLINE = "market_offline";
    private static final String DUPLICATED_IDENTIFIER = "duplicated_identifier";
    // 4xx 이지만 잠시 뒤 다시 요청하면 접수될 수 있는 응답: 요청 시간 초과, 과다 요청 차단, 요청 수 초과
    private static final Set<Integer> TEMPORARY_CLIENT_ERRORS = Set.of(408, 418, 429);

    private final RestClient restClient;
    private final JsonMapper jsonMapper;

    public UpbitOrderClient(RestClient upbitRestClient, JsonMapper jsonMapper) {
        this.restClient = upbitRestClient;
        this.jsonMapper = jsonMapper;
    }

    /**
     * 업비트에 시장가 매수 주문(price 방식)을 요청합니다.
     * 지정한 원화 금액(krwAmount)만큼 전액 매수합니다.
     *
     * <p>identifier는 업비트가 계정 단위로 중복을 거부하는 사용자 지정 주문 식별자입니다.
     * 동일 identifier로 재요청하면 새 주문이 생기지 않으므로 중복 매수를 막을 수 있고,
     * 응답이 유실되어도 {@link #findOrderByIdentifier}로 접수 여부를 확인할 수 있습니다.
     *
     * <p>실패는 둘로 나눕니다. 업비트가 요청을 거절했으면(잔액 부족 등) 이 요청으로 주문이 생기지 않은 것이 확실합니다.
     * 응답을 받지 못했거나 일시적인 오류면 주문이 접수됐는지 알 수 없습니다.
     *
     * @param market 매수할 코인 마켓 (예: KRW-BTC)
     * @param krwAmount 매수할 총 금액
     * @param accessKey 업비트 API Access Key
     * @param secretKey 업비트 API Secret Key
     * @param identifier 주문 멱등 식별자 (결제 이벤트당 고유)
     * @return 주문 요청 결과
     * @throws UpbitOrderFailedException 업비트가 주문을 거절한 경우
     * @throws UpbitOrderUnconfirmedException 주문이 접수됐는지 알 수 없는 경우
     */
    public UpbitOrderResponse placeMarketBuyOrder(String market, int krwAmount, String accessKey, String secretKey, String identifier) {
        try {
            Map<String, Object> params = new LinkedHashMap<>();
            params.put("market", market);
            params.put("side", "bid");
            params.put("price", String.valueOf(krwAmount));
            params.put("ord_type", "price");
            params.put("identifier", identifier);

            String queryString = UpbitAuthUtil.buildQueryString(params);
            String token = UpbitAuthUtil.generateToken(accessKey, secretKey, queryString);

            UpbitOrderResponse order = restClient.post()
                    .uri("/v1/orders")
                    .header(HttpHeaders.AUTHORIZATION, token)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(params)
                    .retrieve()
                    .onStatus(status -> status.value() == 403, (request, response) -> handleForbidden(response))
                    .body(UpbitOrderResponse.class);
            return requireUuid(order);
        } catch (UpbitInvalidKeyException | UpbitOrderUnconfirmedException e) {
            throw e;
        } catch (RestClientResponseException e) {
            if (isRejected(e)) {
                throw new UpbitOrderFailedException(UpbitErrorUtil.describe(e));
            }
            throw new UpbitOrderUnconfirmedException(UpbitErrorUtil.describe(e));
        } catch (RestClientException e) {
            throw new UpbitOrderUnconfirmedException(UpbitErrorUtil.describe(e));
        } catch (Exception e) {
            log.error("[UpbitOrderClient] 매수 주문 중 예상하지 못한 오류 - identifier: {}", identifier, e);
            throw new UpbitOrderUnconfirmedException(e.toString());
        }
    }

    /**
     * 업비트는 키 권한이 없을 때뿐 아니라 점검 중일 때도 주문을 403으로 거절합니다.
     * 점검이면 키에는 문제가 없으므로 재연동을 안내하지 않도록 구분합니다. 바로 이어지는 식별자 조회에도 같은 기준을 씁니다.
     */
    private void handleForbidden(ClientHttpResponse response) throws IOException {
        String body = StreamUtils.copyToString(response.getBody(), StandardCharsets.UTF_8);
        if (MARKET_OFFLINE.equals(errorName(body))) {
            throw new UpbitOrderUnconfirmedException("업비트 점검 중 " + MARKET_OFFLINE);
        }
        throw new UpbitInvalidKeyException();
    }

    /**
     * 업비트가 주문을 거절한 것이 확실한 응답인지 확인합니다.
     * 식별자 중복은 먼저 보낸 요청이 접수됐거나 처리되는 중이라는 뜻일 수 있어 거절로 보지 않습니다.
     */
    private boolean isRejected(RestClientResponseException e) {
        return e.getStatusCode().is4xxClientError()
                && !TEMPORARY_CLIENT_ERRORS.contains(e.getStatusCode().value())
                && !DUPLICATED_IDENTIFIER.equals(errorName(e.getResponseBodyAsString()));
    }

    private String errorName(String body) {
        try {
            return jsonMapper.readTree(body).path("error").path("name").asString("");
        } catch (JacksonException e) {
            return "";
        }
    }

    // 주문 번호가 없으면 이후 추적을 할 수 없다. 응답을 받지 못한 것과 같게 다룬다
    private UpbitOrderResponse requireUuid(UpbitOrderResponse order) {
        if (order == null || order.uuid() == null) {
            throw new IllegalStateException("업비트 주문 응답에 주문 번호가 없음");
        }
        return order;
    }

    /**
     * 주문 요청 시 지정한 identifier로 주문을 조회합니다.
     * 주문 응답이 유실됐거나 중복 요청이 거부된 상황에서 실제 접수 여부를 확인하는 용도입니다.
     * 주문이 없다는 응답(404)과 답을 받지 못한 것은 뜻이 다르므로, 비어 있는 결과는 404일 때만 돌려줍니다.
     *
     * @param identifier 주문 요청 시 사용한 식별자
     * @param accessKey 업비트 API Access Key
     * @param secretKey 업비트 API Secret Key
     * @return 조회된 주문. 업비트에 그 식별자의 주문이 없으면 비어 있음
     * @throws UpbitOrderInquiryFailedException 조회에 실패해 주문이 있는지 알 수 없는 경우
     */
    public Optional<UpbitOrderResponse> findOrderByIdentifier(String identifier, String accessKey, String secretKey) {
        try {
            String queryString = "identifier=" + identifier;
            String token = UpbitAuthUtil.generateToken(accessKey, secretKey, queryString);

            UpbitOrderResponse order = restClient.get()
                    .uri("/v1/order?identifier=" + identifier)
                    .header(HttpHeaders.AUTHORIZATION, token)
                    .retrieve()
                    .onStatus(status -> status.value() == 403, (request, response) -> handleForbidden(response))
                    .body(UpbitOrderResponse.class);
            return Optional.of(requireUuid(order));
        } catch (UpbitInvalidKeyException e) {
            throw e;
        } catch (HttpClientErrorException.NotFound e) {
            return Optional.empty();
        } catch (RestClientException e) {
            throw new UpbitOrderInquiryFailedException(UpbitErrorUtil.describe(e));
        } catch (UpbitOrderUnconfirmedException e) {
            throw new UpbitOrderInquiryFailedException(e.getMessage());
        } catch (Exception e) {
            log.error("[UpbitOrderClient] identifier 주문 조회 중 예상하지 못한 오류 - identifier: {}", identifier, e);
            throw new UpbitOrderInquiryFailedException(e.toString());
        }
    }

    /**
     * 생성된 주문의 상세 내역(체결 상태, 거래 내역 등)을 UUID로 조회합니다.
     *
     * @param uuid 조회할 주문 UUID
     * @param accessKey 업비트 API Access Key
     * @param secretKey 업비트 API Secret Key
     * @return 주문 상세 내역 및 체결 정보
     * @throws UpbitOrderInquiryFailedException 조회 실패 시
     */
    public UpbitOrderResponse getOrderDetails(String uuid, String accessKey, String secretKey) {
        try {
            String queryString = "uuid=" + uuid;
            String token = UpbitAuthUtil.generateToken(accessKey, secretKey, queryString);

            return restClient.get()
                    .uri("/v1/order?uuid=" + uuid)
                    .header(HttpHeaders.AUTHORIZATION, token)
                    .retrieve()
                    .body(UpbitOrderResponse.class);
        } catch (UpbitInvalidKeyException e) {
            throw e;
        } catch (RestClientException e) {
            throw new UpbitOrderInquiryFailedException(UpbitErrorUtil.describe(e));
        } catch (Exception e) {
            log.error("[UpbitOrderClient] 주문 내역 조회 중 예상하지 못한 오류 - uuid: {}", uuid, e);
            throw new UpbitOrderInquiryFailedException(e.toString());
        }
    }

    /**
     * 미체결된 주문을 강제 취소합니다.
     *
     * @param uuid 취소할 주문 UUID
     * @param accessKey 업비트 API Access Key
     * @param secretKey 업비트 API Secret Key
     * @return 취소된 주문 내역
     * @throws UpbitOrderCancelFailedException 취소 실패 시
     */
    public UpbitOrderResponse cancelOrder(String uuid, String accessKey, String secretKey) {
        try {
            String queryString = "uuid=" + uuid;
            String token = UpbitAuthUtil.generateToken(accessKey, secretKey, queryString);

            return restClient.delete()
                    .uri("/v1/order?uuid=" + uuid)
                    .header(HttpHeaders.AUTHORIZATION, token)
                    .retrieve()
                    .body(UpbitOrderResponse.class);
        } catch (UpbitInvalidKeyException e) {
            throw e;
        } catch (RestClientException e) {
            throw new UpbitOrderCancelFailedException(UpbitErrorUtil.describe(e));
        } catch (Exception e) {
            log.error("[UpbitOrderClient] 주문 취소 중 예상하지 못한 오류 - uuid: {}", uuid, e);
            throw new UpbitOrderCancelFailedException(e.toString());
        }
    }
}
