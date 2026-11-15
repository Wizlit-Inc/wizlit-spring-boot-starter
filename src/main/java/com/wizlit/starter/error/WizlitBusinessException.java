package com.wizlit.starter.error;

public class WizlitBusinessException extends RuntimeException {
    private final WizlitErrorCode errorCode;

    public WizlitBusinessException(WizlitErrorCode errorCode) {
        super(errorCode.getDefaultDetail());
        this.errorCode = errorCode;
    }

    public WizlitBusinessException(WizlitErrorCode errorCode, String customDetail) {
        super(customDetail != null && !customDetail.isBlank() ? customDetail : errorCode.getDefaultDetail());
        this.errorCode = errorCode;
    }

    public WizlitBusinessException(WizlitErrorCode errorCode, String customDetail, Throwable cause) {
        super(customDetail != null && !customDetail.isBlank() ? customDetail : errorCode.getDefaultDetail(), cause);
        this.errorCode = errorCode;
    }

    public WizlitErrorCode getErrorCode() {
        return errorCode;
    }
}
