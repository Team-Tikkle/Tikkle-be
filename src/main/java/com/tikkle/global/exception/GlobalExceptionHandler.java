package com.tikkle.global.exception;

import com.tikkle.global.response.ApiResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

/**
 * 애플리케이션 전역에서 발생하는 예외를 가로채어, ApiResponse 규격에 맞춰 통일된 형태의 
 * 에러 응답(JSON)을 클라이언트에게 반환하는 글로벌 예외 핸들러입니다.
 */
@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {
    // CustomException
    @ExceptionHandler(CustomException.class)
    public ResponseEntity<ApiResponse<Void>> handleCustomException(CustomException e) {
        ErrorCode errorCode = e.getErrorCode();
        log.warn("[CustomException] : {}", errorCode.getMessage());
        return ResponseEntity
                .status(errorCode.getHttpStatus())
                .body(ApiResponse.error(errorCode));
    }

    // 프론트엔드의 잘못된 파라미터/JSON 입력 에러 (@Valid 실패 시)
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ApiResponse<Void>> handleMethodArgumentNotValidException(MethodArgumentNotValidException e) {
        String errorMessage = e.getBindingResult().getAllErrors().get(0).getDefaultMessage(); // 첫 번째 에러 필드의 메시지

        log.warn("[MethodArgumentNotValidException] : {}", errorMessage);

        return ResponseEntity
                .status(HttpStatus.BAD_REQUEST)
                .body(ApiResponse.error(
                        ErrorCode.INVALID_INPUT_VALUE.getCode(),
                        errorMessage != null ? errorMessage : ErrorCode.INVALID_INPUT_VALUE.getMessage()));
    }

    // JSON 형식이 아예 깨져서 넘어왔을 때
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ApiResponse<Void>> handleHttpMessageNotReadableException(HttpMessageNotReadableException e) {
        log.warn("[HttpMessageNotReadableException]", e);
        return ResponseEntity
                .status(ErrorCode.INVALID_INPUT_VALUE.getHttpStatus())
                .body(ApiResponse.error(ErrorCode.INVALID_INPUT_VALUE.getCode(), "JSON 파싱 에러입니다. 형식을 확인해주세요."));
    }

    // 지원하지 않는 HTTP 메서드 호출 에러 (GET인데 POST로 보냈을 때)
    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<ApiResponse<Void>> handleHttpRequestMethodNotSupportedException(HttpRequestMethodNotSupportedException e) {
        log.warn("[HttpRequestMethodNotSupportedException]", e);
        return ResponseEntity
                .status(ErrorCode.METHOD_NOT_ALLOWED.getHttpStatus())
                .body(ApiResponse.error(ErrorCode.METHOD_NOT_ALLOWED));
    }

    // 잘못된 주소(URL)로 요청을 보냈을 때 (404 Not Found)
    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<ApiResponse<Void>> handleNoResourceFoundException(NoResourceFoundException e) {
        log.warn("[NoResourceFoundException] 잘못된 URL 요청: {}", e.getResourcePath());

        return ResponseEntity
                .status(ErrorCode.URL_NOT_FOUND.getHttpStatus())
                .body(ApiResponse.error(ErrorCode.URL_NOT_FOUND));
    }

    // 파일 업로드 용량 초과 에러
    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<ApiResponse<Void>> handleMaxUploadSizeExceededException(MaxUploadSizeExceededException e) {
        log.warn("[MaxUploadSizeExceededException]", e);
        return ResponseEntity
                .status(ErrorCode.FILE_SIZE_EXCEEDED.getHttpStatus())
                .body(ApiResponse.error(ErrorCode.FILE_SIZE_EXCEEDED));
    }

    // 클라이언트가 이미 연결을 끊어 응답을 쓸 수 없을 때 (SSE 구독 중 2차 인증을 하러 앱을 떠난 경우 등)
    // 보낼 곳이 없으므로 아무것도 쓰지 않는다(null = 처리 끝, 본문 없음). 끊김은 SseConnectionManager가 WARN으로 남긴다
    @ExceptionHandler(AsyncRequestNotUsableException.class)
    public ResponseEntity<Void> handleAsyncRequestNotUsableException(AsyncRequestNotUsableException e) {
        log.debug("[AsyncRequestNotUsableException] 연결이 끊긴 응답 - {}", e.getMessage());
        return null;
    }

    // 그 외 예측하지 못한 모든 서버 에러 (최후의 보루)
    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiResponse<Void>> handleException(Exception e) {
        log.error("[Unhandled Exception] : ", e);
        return ResponseEntity
                .status(ErrorCode.INTERNAL_SERVER_ERROR.getHttpStatus())
                .body(ApiResponse.error(ErrorCode.INTERNAL_SERVER_ERROR));
    }
}