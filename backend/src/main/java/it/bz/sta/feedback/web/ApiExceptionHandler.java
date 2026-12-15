package it.bz.sta.feedback.web;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Errors use {@code {"error": message, "code": sqlstate}} — the same message and
 * code the portal used to receive from PostgREST, so it can keep showing them.
 */
@RestControllerAdvice
public class ApiExceptionHandler {
    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    @ExceptionHandler(ApiException.class)
    ResponseEntity<Map<String, Object>> api(ApiException ex) {
        return body(ex.status(), ex.getMessage(), ex.code());
    }

    @ExceptionHandler(DataAccessException.class)
    ResponseEntity<Map<String, Object>> database(DataAccessException ex) {
        SQLException sql = findSql(ex);
        String state = sql == null ? null : sql.getSQLState();
        String message = sql == null ? null : serverMessage(sql);
        if (state == null) {
            log.error("Database failure", ex);
            return body(HttpStatus.SERVICE_UNAVAILABLE, "The database is unavailable. Please retry.", null);
        }
        HttpStatus status = switch (state) {
            case "42501" -> HttpStatus.FORBIDDEN;            // insufficient privilege (access checks)
            case "40001", "40P01" -> HttpStatus.CONFLICT;    // concurrent change, retry
            case "P0001", "22P02", "22023", "22001", "22003", "23502", "23514" -> HttpStatus.BAD_REQUEST;
            case "23505", "23503" -> HttpStatus.CONFLICT;
            default -> null;
        };
        if (status == null) {
            log.error("Unexpected database error {}", state, ex);
            return body(HttpStatus.INTERNAL_SERVER_ERROR, "The request could not be completed.", state);
        }
        return body(status, message, state);
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MissingServletRequestParameterException.class,
            MethodArgumentTypeMismatchException.class, HttpMediaTypeNotSupportedException.class})
    ResponseEntity<Map<String, Object>> badInput(Exception ex) {
        return body(HttpStatus.BAD_REQUEST, "Invalid request.", null);
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    ResponseEntity<Map<String, Object>> tooLarge(Exception ex) {
        return body(HttpStatus.PAYLOAD_TOO_LARGE, "Photo does not meet the current size/type policy", null);
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    ResponseEntity<Map<String, Object>> method(Exception ex) {
        return body(HttpStatus.METHOD_NOT_ALLOWED, "Method not allowed.", null);
    }

    @ExceptionHandler(NoResourceFoundException.class)
    ResponseEntity<Map<String, Object>> missing(Exception ex) {
        return body(HttpStatus.NOT_FOUND, "Not found.", null);
    }

    @ExceptionHandler(software.amazon.awssdk.core.exception.SdkException.class)
    ResponseEntity<Map<String, Object>> storage(Exception ex) {
        log.error("Photo storage failure", ex);
        return body(HttpStatus.SERVICE_UNAVAILABLE, "The photo could not be stored. Please retry.", null);
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<Map<String, Object>> unexpected(Exception ex) {
        log.error("Unexpected failure", ex);
        return body(HttpStatus.INTERNAL_SERVER_ERROR, "The request could not be completed.", null);
    }

    private static SQLException findSql(Throwable ex) {
        for (Throwable t = ex; t != null; t = t.getCause()) {
            if (t instanceof SQLException sql) return sql;
        }
        return null;
    }

    private static String serverMessage(SQLException sql) {
        if (sql instanceof org.postgresql.util.PSQLException pg && pg.getServerErrorMessage() != null
                && pg.getServerErrorMessage().getMessage() != null) {
            return pg.getServerErrorMessage().getMessage();
        }
        return "The request could not be completed.";
    }

    static ResponseEntity<Map<String, Object>> body(HttpStatus status, String message, String code) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", message);
        if (code != null) body.put("code", code);
        return ResponseEntity.status(status).body(body);
    }
}
