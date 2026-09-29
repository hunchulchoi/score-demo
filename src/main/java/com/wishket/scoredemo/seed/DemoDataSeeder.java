package com.wishket.scoredemo.seed;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 데모 주문 시드: buyer-a(항목 2개, 부분취소 시연용)·buyer-b(항목 1개)가
 * 'pending' 주문을 보유한다. entitlement는 없다 — 운영자가
 * {@code POST /api/admin/events}로 payment.approved를 내면 생성된다(M2-1).
 * buyer에게 pending 주문이 없으면 하나를 만든다 — 이벤트 플로우 시연용
 * pending 주문이 항상 존재하도록 보장한다(승인된 주문은 건드리지 않음).
 *
 * <p>M2-5: 거부 사유를 시연 화면에서 바로 재현할 수 있게 buyer-a에게
 * 환불됨(revoked)·만료·횟수 소진 상태의 주문을 추가로 심는다.
 */
@Service
@ConditionalOnProperty(name = "score.seed.enabled", havingValue = "true")
public class DemoDataSeeder {

    private static final Logger log = LoggerFactory.getLogger(DemoDataSeeder.class);

    private final JdbcTemplate jdbc;
    private final org.springframework.beans.factory.ObjectProvider<com.wishket.scoredemo.copies.CopyService> copies;

    @org.springframework.beans.factory.annotation.Autowired
    public DemoDataSeeder(JdbcTemplate jdbc,
                          org.springframework.beans.factory.ObjectProvider<com.wishket.scoredemo.copies.CopyService> copies) {
        this.jdbc = jdbc;
        this.copies = copies;
    }

    /** 테스트용 — 사본 생성 없이 시드만 */
    DemoDataSeeder(JdbcTemplate jdbc) {
        this(jdbc, null);
    }

    public void run() {
        seedOrder("buyer-a", "prod-score-001", "prod-score-002");
        seedOrder("buyer-b", "prod-score-003");
        // UI에서 거부 사유 재현용 데모 상태 — 멱등. 이력 시드는 각 주문의
        // itemId에 직접 연결해 같은 상품의 다른 주문에 붙지 않게 한다
        Long refunded = seedDeniedState("buyer-a", "refunded", "revoked",
                null, 5, 1, "prod-score-004");
        Long expired = seedDeniedState("buyer-a", "paid", "active",
                java.sql.Timestamp.from(java.time.Instant.now()
                        .minus(java.time.Duration.ofDays(1))),
                5, 1, "prod-score-005"); // 만료 경과 — ENTITLEMENT_EXPIRED
        seedDeniedState("buyer-a", "paid", "active",
                java.sql.Timestamp.from(java.time.Instant.now()
                        .minus(java.time.Duration.ofDays(7))),
                5, 0, "prod-score-003");
        Long expiredLate = seedDeniedState("buyer-a", "paid", "active",
                java.sql.Timestamp.from(java.time.Instant.now()
                        .minus(java.time.Duration.ofDays(30))),
                5, 0, "prod-score-007");
        Long exhausted = seedDeniedState("buyer-a", "paid", "exhausted",
                null, 2, 2, "prod-score-006");
        // M3-3: 운영자 화면에서 사유별 시도 이력·사본 실패 이력을 바로
        // 보여주기 위한 감사 시드 — 모두 멱등
        seedAttemptHistory(refunded, expired, exhausted, expiredLate);
    }

    /** decision·reason과 앵커(회수/만료/현재) 기준 시각 오프셋(초). */
    private record AttemptSpec(String decision, String reason,
                               long offsetSeconds) {}

    /**
     * 사유별 download_attempt 이력을 심는다. entitlement가 있어야 기록이
     * 남는 스키마라, 각 거부 상태 주문의 권한에 "그 주문에서 실제로
     * 발생했을" 이력만 붙인다(합성 데이터만, 객체 키·개인정보 없음).
     * NOT_FOUND는 존재 은닉 경로라 entitlement 없이 기록되지 않는다 —
     * DB 감사에 남길 수 없는 게 설계이며 로그로만 확인된다.
     */
    private void seedAttemptHistory(Long refundedItem, Long expiredItem,
                                    Long exhaustedItem, Long lateItem) {
        // 시각 규칙(seq31): allowed는 권한 무효화 이전, denied는 이후 —
        // 운영자 화면이 '허용 → 회수/만료 → 거부' 순으로 읽혀야 한다.
        // 앵커는 revoked_at → expires_at → 없으면 현재 시각.
        // 환불 주문: 결제~다운로드 1회 → 환불 → 재시도는 ORDER_NOT_PAID 거부
        seedAttempts(refundedItem,
                new AttemptSpec("allowed", null, -7_200),
                new AttemptSpec("denied", "ORDER_NOT_PAID", 3_600));
        // 만료 권한: 유효기간 내 1회 다운로드 → 만료 후 재시도는 거부
        seedAttempts(expiredItem,
                new AttemptSpec("allowed", null, -86_400),
                new AttemptSpec("denied", "ENTITLEMENT_EXPIRED", 3_600));
        // 소진 권한: 2/2 사용(=download_count) → 추가 요청은 거부.
        // 회수·만료 앵커가 없으므로 현재 시각 기준 과거로 심는다
        seedAttempts(exhaustedItem, java.time.Instant.now(),
                new AttemptSpec("allowed", null, -7_200),
                new AttemptSpec("allowed", null, -3_600),
                new AttemptSpec("denied", "ENTITLEMENT_EXHAUSTED", -1_800));
        // 사본 생성 실패 이력: M3-1의 stage/code 규약을 그대로 사용.
        // retryable 실패 뒤의 "재시도 성공"은 실제 사본 생성으로 증명 —
        // 실패 시도 옆에 준비 완료 사본이 보인다
        seedCopyAttempt(exhaustedItem, "upload", "S3_ERROR", true,
                "합성 재시도 가능 실패 — 이후 재시도로 성공한 이력 시연용",
                java.sql.Timestamp.from(java.time.Instant.now()
                        .minusSeconds(9_000)));
        seedCopyAttempt(lateItem, "render", "PDF_REJECTED", false,
                "합성 입력 거부 — 재시도 불가 실패 시연용",
                java.sql.Timestamp.from(java.time.Instant.now()
                        .minusSeconds(10_800)));
        if (copies != null && exhaustedItem != null) {
            try {
                copies.getIfAvailable().getOrCreate(exhaustedItem);
            } catch (RuntimeException e) {
                log.warn("시연용 사본 생성 실패 — 재시도 성공 이력은 건너뜀: {}",
                        e.getMessage());
            }
        }
    }

    private void seedAttempts(Long itemId, AttemptSpec... specs) {
        seedAttempts(itemId, null, specs);
    }

    private void seedAttempts(Long itemId, java.time.Instant anchorOverride,
                              AttemptSpec... specs) {
        if (itemId == null) {
            return;
        }
        var ctx = jdbc.queryForList(
                "SELECT e.id AS ent_id, e.revoked_at, e.expires_at, "
                        + "o.created_at AS order_created "
                        + "FROM entitlement e "
                        + "JOIN order_item i ON i.id = e.order_item_id "
                        + "JOIN orders o ON o.id = i.order_id "
                        + "WHERE e.order_item_id = ? LIMIT 1",
                itemId);
        if (ctx.isEmpty()) {
            return;
        }
        Long entId = ((Number) ctx.get(0).get("ent_id")).longValue();
        java.time.Instant anchor = anchorOverride != null ? anchorOverride
                : toInstant(ctx.get(0).get("revoked_at"),
                        ctx.get(0).get("expires_at"),
                        ctx.get(0).get("order_created"));
        // 구버전 시드가 reason을 문자열 'null'로 심은 흔적을 먼저 정리 —
        // 정리 후에 카운트해야 목표 건수가 정확하다
        jdbc.update("UPDATE download_attempt SET reason = NULL "
                + "WHERE entitlement_id = ? AND reason = 'null'", entId);
        // (decision, reason)별 목표 건수에서 이미 있는 수를 뺀 만큼만 삽입.
        // 키는 문자열 결합이 아니라 레코드 — reason=null이 "null"로
        // 문자열화되는 걸 막는다.
        var wanted = new java.util.LinkedHashMap<AttemptSpec, Integer>();
        for (var s : specs) {
            wanted.merge(s, 1, Integer::sum);
        }
        // 모든 spec의 목표 시각 — 이미 다른 spec에 배정된 행은 훔치지 않는다
        var targets = wanted.keySet().stream()
                .map(s -> java.sql.Timestamp.from(
                        anchor.plusSeconds(s.offsetSeconds())))
                .toList();
        wanted.forEach((spec, target) -> {
            var at = java.sql.Timestamp.from(
                    anchor.plusSeconds(spec.offsetSeconds()));
            int have = jdbc.queryForObject(
                    "SELECT count(*) FROM download_attempt "
                            + "WHERE entitlement_id = ? AND decision = ? "
                            + "AND reason IS NOT DISTINCT FROM ? "
                            + "AND attempted_at = ?",
                    Integer.class, entId, spec.decision(), spec.reason(), at);
            // 이전 실행이 심은 같은 (decision,reason)의 시각이 틀린 행은
            // 이 spec의 시각으로 옮긴다 — 중복 삽입 대신 정규화. 목표 시각
            // 목록에 있는(다른 spec이 배정한) 행은 건드리지 않는다
            if (have < target) {
                String notIn = targets.stream()
                        .map(t -> "?")
                        .reduce((a, b) -> a + "," + b).orElse("NULL");
                var args = new java.util.ArrayList<Object>();
                args.add(at); args.add(entId); args.add(spec.decision());
                args.add(spec.reason()); args.addAll(targets);
                args.add(target - have);
                have += jdbc.update(
                        "UPDATE download_attempt SET attempted_at = ? "
                                + "WHERE id IN (SELECT id FROM download_attempt "
                                + " WHERE entitlement_id = ? AND decision = ? "
                                + " AND reason IS NOT DISTINCT FROM ? "
                                + " AND attempted_at NOT IN (" + notIn + ")"
                                + " ORDER BY id LIMIT ?)",
                        args.toArray());
            }
            for (int i = have; i < target; i++) {
                jdbc.update(
                        "INSERT INTO download_attempt(entitlement_id, "
                                + "decision, reason, attempted_at) "
                                + "VALUES (?, ?, ?, ?)",
                        entId, spec.decision(), spec.reason(), at);
            }
        });
        // allowed 이력 수와 download_count를 일치시킨다 — 기존 시드가
        // 이전 규격(count=0)으로 남아 있어도 화면의 남은 횟수와 이력이 맞게
        jdbc.update(
                "UPDATE entitlement SET download_count = "
                        + "(SELECT count(*) FROM download_attempt "
                        + " WHERE entitlement_id = ? AND decision = 'allowed') "
                        + "WHERE id = ? AND download_count < "
                        + "(SELECT count(*) FROM download_attempt "
                        + " WHERE entitlement_id = ? AND decision = 'allowed')",
                entId, entId, entId);
        // seq31 후속: 주문 생성 시각이 시도 이력보다 앞서야 한다 —
        // '주문 전에 다운로드'로 읽히지 않게 생성 시각을 당긴다
        jdbc.update(
                "UPDATE orders SET created_at = "
                        + "(SELECT min(da.attempted_at) - interval '1 hour' "
                        + " FROM download_attempt da JOIN entitlement e2 "
                        + "  ON e2.id = da.entitlement_id "
                        + " WHERE e2.order_item_id = ?) "
                        + "WHERE id = (SELECT order_id FROM order_item "
                        + " WHERE id = ?) "
                        + "AND created_at > (SELECT min(da.attempted_at) "
                        + " FROM download_attempt da JOIN entitlement e2 "
                        + "  ON e2.id = da.entitlement_id "
                        + " WHERE e2.order_item_id = ?)",
                itemId, itemId, itemId);
    }

    private static java.time.Instant toInstant(Object... ts) {
        for (Object t : ts) {
            if (t instanceof java.sql.Timestamp x) {
                return x.toInstant();
            }
            if (t instanceof java.time.OffsetDateTime x) {
                return x.toInstant();
            }
        }
        return java.time.Instant.now();
    }

    private void seedCopyAttempt(Long itemId, String stage, String code,
                                 boolean retryable, String detail,
                                 java.sql.Timestamp createdAt) {
        if (itemId == null) {
            return;
        }
        int have = jdbc.queryForObject(
                "SELECT count(*) FROM copy_attempt WHERE order_item_id = ? "
                        + "AND stage = ? AND code = ?",
                Integer.class, itemId, stage, code);
        if (have == 0) {
            jdbc.update(
                    "INSERT INTO copy_attempt(order_item_id, stage, code, "
                            + "retryable, detail, created_at) "
                            + "VALUES (?, ?, ?, ?, ?, ?)",
                    itemId, stage, code, retryable, detail, createdAt);
        }
    }

    /** 특정 거부 상태의 데모 주문을 하나 심는다 — 같은 조합이 있으면 건너뜀.
     *  반환: 해당 상태 주문의 order_item id(존재해도 조회해서 돌려줌). */
    private Long seedDeniedState(String buyerId, String orderStatus,
                                 String entStatus, java.sql.Timestamp expiresAt,
                                 int maxDownloads, int downloadCount,
                                 String productId) {
        Long itemId = jdbc.query(
                        "SELECT oi.id FROM orders o JOIN order_item oi "
                                + "ON oi.order_id = o.id "
                                + "WHERE o.buyer_id = ? AND o.status = ? "
                                + "AND oi.product_id = ? "
                                + "ORDER BY oi.id DESC LIMIT 1",
                        (rs, n) -> rs.getLong(1),
                        buyerId, orderStatus, productId)
                .stream().findFirst().orElse(null);
        if (itemId != null) {
            return itemId;
        }
        Long orderId = jdbc.queryForObject(
                "INSERT INTO orders(buyer_id, status) VALUES (?, ?) RETURNING id",
                Long.class, buyerId, orderStatus);
        itemId = jdbc.queryForObject(
                "INSERT INTO order_item(order_id, product_id) VALUES (?, ?) "
                        + "RETURNING id", Long.class, orderId, productId);
        jdbc.update("INSERT INTO entitlement(order_item_id, status, expires_at, "
                        + "max_downloads, download_count, revoked_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?)",
                itemId, entStatus, expiresAt, maxDownloads, downloadCount,
                "revoked".equals(entStatus) ? new java.sql.Timestamp(
                        System.currentTimeMillis()) : null);
        log.info("거부 시연 시드: {} order={} {} / entitlement {}", buyerId, orderId,
                orderStatus, entStatus);
        return itemId;
    }

    private void seedOrder(String buyerId, String... productIds) {
        Integer pending = jdbc.queryForObject(
                "SELECT count(*) FROM orders WHERE buyer_id = ? AND status = 'pending'",
                Integer.class, buyerId);
        if (pending != null && pending > 0) {
            return;
        }
        Long orderId = jdbc.queryForObject(
                "INSERT INTO orders(buyer_id, status) VALUES (?, 'pending') RETURNING id",
                Long.class, buyerId);
        for (String productId : productIds) {
            jdbc.update("INSERT INTO order_item(order_id, product_id) VALUES (?, ?)",
                    orderId, productId);
        }
        log.info("데모 주문 시드: {} → {} (pending, {}항목)", buyerId, orderId,
                productIds.length);
    }
}
