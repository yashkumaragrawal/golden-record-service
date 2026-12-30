package com.helio.goldenrecord.config;

import com.helio.goldenrecord.ingest.BadRecordException;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.ErrorResponse;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

/** Error codes only. Exception messages can contain member data, so they are never returned or logged. */
@RestControllerAdvice
public class ErrorHandler {
    private static final Logger log = LoggerFactory.getLogger(ErrorHandler.class);

    @ExceptionHandler
    ResponseEntity<Map<String, String>> handle(Exception e) {
        if (e instanceof ApiException a) return body(a.status().value(), a.getMessage());
        if (e instanceof BadRecordException) return body(422, e.getMessage());
        if (e instanceof HttpMessageNotReadableException) return body(400, "INVALID_JSON");
        if (e instanceof MethodArgumentTypeMismatchException) return body(400, "INVALID_PARAMETER");
        if (e instanceof ErrorResponse r) {
            HttpStatus s = HttpStatus.resolve(r.getStatusCode().value());
            return body(r.getStatusCode().value(), s == null ? "ERROR" : s.name());
        }
        boolean storeDown = e instanceof DataAccessResourceFailureException
                || e instanceof CannotCreateTransactionException;
        StackTraceElement at = null;
        for (StackTraceElement s : e.getStackTrace()) {
            if (s.getClassName().startsWith("com.helio") && at == null) at = s;
        }
        log.atError().addKeyValue("event", "unhandled_error").addKeyValue("error_type", e.getClass().getName())
                .addKeyValue("at", String.valueOf(at)).log("request failed");
        return storeDown ? body(503, "STORE_UNAVAILABLE") : body(500, "INTERNAL_ERROR");
    }

    private static ResponseEntity<Map<String, String>> body(int status, String code) {
        return ResponseEntity.status(status).body(Map.of("error", code));
    }
}
