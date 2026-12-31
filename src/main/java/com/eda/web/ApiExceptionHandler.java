package com.eda.web;

import com.eda.exception.ConcurrentExtractionException;
import com.eda.exception.EdaException;
import com.eda.store.SnapshotInvalidException;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.ServletRequestBindingException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.NoHandlerFoundException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.util.LinkedHashMap;
import java.util.Map;

@RestControllerAdvice
public class ApiExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Map<String, Object>> handleResponseStatus(
            ResponseStatusException e, HttpServletRequest req) {
        HttpStatus status = HttpStatus.resolve(e.getStatusCode().value());
        return body(status != null ? status : HttpStatus.INTERNAL_SERVER_ERROR, "request status: "+(status!=null?status.value():500), req);
    }

    @ExceptionHandler(ConcurrentExtractionException.class)
    public ResponseEntity<Map<String, Object>> handleConflict(
            ConcurrentExtractionException e, HttpServletRequest req) {
        return body(HttpStatus.CONFLICT,"request conflicts with current state",req);
    }

    @ExceptionHandler(SnapshotInvalidException.class)
    public ResponseEntity<Map<String, Object>> handleInvalidSnapshot(
            SnapshotInvalidException e, HttpServletRequest req) {
        return body(HttpStatus.UNPROCESSABLE_ENTITY,"invalid snapshot",req);
    }

    @ExceptionHandler({NoResourceFoundException.class, NoHandlerFoundException.class})
    public ResponseEntity<Map<String, Object>> handleNotFound(
            Exception e, HttpServletRequest req) {
        return body(HttpStatus.NOT_FOUND, "resource not found", req);
    }

    @ExceptionHandler({
            IllegalArgumentException.class,
            EdaException.class,
            HttpMessageNotReadableException.class,
            ServletRequestBindingException.class,
            MethodArgumentTypeMismatchException.class
    })
    public ResponseEntity<Map<String, Object>> handleBadRequest(
            Exception e, HttpServletRequest req) {
        return body(HttpStatus.BAD_REQUEST,"request rejected",req);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, Object>> handleUnexpected(
            Exception e, HttpServletRequest req) {
        log.error("unhandled API error type {}",e.getClass().getSimpleName());
        return body(HttpStatus.INTERNAL_SERVER_ERROR, "internal server error", req);
    }

    private ResponseEntity<Map<String, Object>> body(
            HttpStatus status, String message, HttpServletRequest req) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", status.value());
        out.put("error", status.getReasonPhrase());
        out.put("message", message);
        out.put("code",switch(status.value()){
            case 400->"INVALID_REQUEST";case 401->"AUTH_REQUIRED";case 403->"FORBIDDEN";
            case 404->"NOT_FOUND";case 409->"CONFLICT";case 413->"QUOTA_EXCEEDED";
            case 422->"INVALID_SNAPSHOT";case 429->"RATE_LIMIT";case 503->"UNAVAILABLE";
            default->"SERVER_ERROR";});
        return ResponseEntity.status(status).body(out);
    }
}
