package com.couponrush.batch.result;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;

/**
 * 집계 대상 = 발급 종료 시각이 그 날짜(지정한 시간대) 안인 이벤트. [그날 0시, 다음 날 0시) — 시작 포함, 끝 미포함
 * (발급 기간 [issueStartAt, issueEndAt) 과 같은 규칙. 자정에 끝나는 이벤트는 "그 다음 날"이 아니라 "자정이 속한 날"로 한 번만 잡힌다).
 */
public record TargetDateRange(Instant from, Instant to) {

    public static TargetDateRange of(LocalDate date, ZoneId zone) {
        return new TargetDateRange(date.atStartOfDay(zone).toInstant(), date.plusDays(1).atStartOfDay(zone).toInstant());
    }
}
