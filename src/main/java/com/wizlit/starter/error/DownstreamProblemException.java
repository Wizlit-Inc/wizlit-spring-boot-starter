package com.wizlit.starter.error;

public class DownstreamProblemException extends RuntimeException {
    private final String originService;
    private final int originStatus;
    private final String originDetail;
    private final String existingTraceId; // 다운스트림이 이미 채번한 ERR-XXXXXX (타임아웃 시 null)

    public DownstreamProblemException(String originService, int originStatus, String originDetail, String existingTraceId, Throwable cause) {
        super(originDetail, cause);
        this.originService = originService;
        this.originStatus = originStatus;
        this.originDetail = originDetail;
        this.existingTraceId = (existingTraceId != null && existingTraceId.startsWith("ERR-")) ? existingTraceId : null;
    }

    public String getOriginService() { return originService; }
    public int getOriginStatus() { return originStatus; }
    public String getOriginDetail() { return originDetail; }
    public String getExistingTraceId() { return existingTraceId; }
}
