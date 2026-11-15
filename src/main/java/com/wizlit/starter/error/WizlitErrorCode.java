package com.wizlit.starter.error;

import org.springframework.http.HttpStatusCode;

public interface WizlitErrorCode {
    String getCode();
    HttpStatusCode getStatus();
    String getTitle();
    String getDefaultDetail();
}
