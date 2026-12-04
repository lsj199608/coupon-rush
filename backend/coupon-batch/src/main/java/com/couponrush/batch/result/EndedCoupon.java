package com.couponrush.batch.result;

import java.time.Instant;

/** 리더가 읽는 한 건 = 끝난 이벤트 (coupons 한 행에서 집계에 필요한 값만) */
public record EndedCoupon(long id, int totalQuantity, int issuedQuantity, Instant issueStartAt) {
}
