package com.eda.web;

import com.eda.exception.ConcurrentExtractionException;
import com.eda.exception.EdaException;
import com.eda.store.SnapshotInvalidException;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.server.ResponseStatusException;

import java.util.LinkedHashMap;
import java.util.Map;

@RestControllerAdvice
public class ApiExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Map<String, Object>> handleResponseStatus(
            ResponseStatusException e, HttpServletRequest req) {
        HttpStatus status = HttpStatus.resolve(e.getStatusCode().value());
        return body(status != null ? status : HttpStatus.INTERNAL_SERVER_ERROR, e.getReason(), req);
    }

    @ExceptionHandler(ConcurrentExtractionException.class)
    public ResponseEntity<Map<String, Object>> handleConflict(
            ConcurrentExtractionException e, HttpServletRequest req) {
        return body(HttpStatus.CONFLICT, e.getMessage(), req);
    }

    @ExceptionHandler(SnapshotInvalidException.class)
    public ResponseEntity<Map<String, Object>> handleInvalidSnapshot(
            SnapshotInvalidException e, HttpServletRequest req) {
        return body(HttpStatus.UNPROCESSABLE_ENTITY, e.getMessage(), req);
    }

    @ExceptionHandler({IllegalArgumentException.class, EdaException.class})
    public ResponseEntity<Map<String, Object>> handleBadRequest(
            RuntimeException e, HttpServletRequest req) {
        return body(HttpStatus.BAD_REQUEST, e.getMessage(), req);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, Object>> handleUnexpected(
            Exception e, HttpServletRequest req) {
        log.error("unhandled error on {} {}", req.getMethod(), req.getRequestURI(), e);
        return body(HttpStatus.INTERNAL_SERVER_ERROR, "internal server error", req);
    }

    private ResponseEntity<Map<String, Object>> body(
            HttpStatus status, String message, HttpServletRequest req) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", status.value());
        out.put("error", status.getReasonPhrase());
        out.put("message", message);
        out.put("path", req.getRequestURI());
        return ResponseEntity.status(status).body(out);
    }
}
