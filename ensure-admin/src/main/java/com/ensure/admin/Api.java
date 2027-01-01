package com.ensure.admin;

import jakarta.servlet.http.*;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.resource.NoResourceFoundException;
import org.springframework.web.bind.ServletRequestBindingException;
import org.springframework.http.converter.HttpMessageNotReadableException;
import java.util.*;

@RestControllerAdvice
class Api {
    record Envelope(int code,String message,Object data,String requestId) {}
    static class Problem extends RuntimeException {
        final int status;
        Problem(int status,String code) { super(code); this.status=status; }
    }
    static void require(boolean ok,int status,String message) {
        if (!ok) throw new Problem(status,message);
    }
    static Envelope reply(HttpServletRequest request,int status,String message,Object data) {
        return new Envelope(status<400?0:status,message,data,(String)request.getAttribute("rid"));
    }
    static Envelope ok(HttpServletRequest r,Object data) { return reply(r,200,"success",data); }

    @ExceptionHandler(Exception.class)
    ResponseEntity<Envelope> failed(Exception ex,HttpServletRequest request) {
        Problem p=switch(ex) {
            case Problem known -> known;
            case NoResourceFoundException ignored -> new Problem(404,"NOT_FOUND");
            case org.springframework.dao.DuplicateKeyException ignored -> new Problem(409,"CONFLICT");
            case org.springframework.dao.DataAccessException ignored -> new Problem(503,"DATABASE_UNAVAILABLE");
            case org.springframework.web.HttpRequestMethodNotSupportedException ignored -> new Problem(405,"METHOD");
            case org.springframework.web.HttpMediaTypeNotSupportedException ignored -> new Problem(415,"MEDIA_TYPE");
            default -> ex instanceof IllegalArgumentException || ex instanceof HttpMessageNotReadableException
                    || ex instanceof ServletRequestBindingException || ex instanceof org.springframework.beans.TypeMismatchException
                    ? new Problem(400,"INVALID_REQUEST") : new Problem(500,"INTERNAL");
        };
        return ResponseEntity.status(p.status).body(reply(request,p.status,p.getMessage(),request.getAttribute("labDiagnostic")));
    }

    static String id() { return UUID.randomUUID().toString(); }
    static long now() { return System.currentTimeMillis(); }
}
