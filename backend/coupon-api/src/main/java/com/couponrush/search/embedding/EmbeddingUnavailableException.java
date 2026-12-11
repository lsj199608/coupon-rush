package com.couponrush.search.embedding;

/** embedding-service 를 못 쓴다 (꺼짐·느림·인증 실패·이상한 응답). 쿠폰 생성·검색에는 번지지 않게 잡아서 처리한다 */
public class EmbeddingUnavailableException extends RuntimeException {

    public EmbeddingUnavailableException(String message) {
        super(message);
    }

    public EmbeddingUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
