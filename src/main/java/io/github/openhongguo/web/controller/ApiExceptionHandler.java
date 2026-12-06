package io.github.openhongguo.web.controller;

import io.github.openhongguo.web.model.OpenHongguoException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.LinkedHashMap;
import java.util.Map;

@RestControllerAdvice(basePackages = "io.github.openhongguo.web.controller")
public class ApiExceptionHandler {

    @ExceptionHandler(OpenHongguoException.class)
    public ResponseEntity<Map<String, Object>> handleOpenHongguo(OpenHongguoException ex) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", ex.getCode().name());
        body.put("message", ex.getMessage());
        body.put("retryable", ex.isRetryable());
        if (ex.getRetryAfterMs() > 0) {
            body.put("retryAfterMs", ex.getRetryAfterMs());
        }
        return ResponseEntity.status(ex.getHttpStatus()).body(body);
    }
}
