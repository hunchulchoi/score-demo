package com.wishket.scoredemo.events;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 로컬 전용 모의 결제 이벤트 처리기. 실 카페24/PG 웹훅이 아니다.
 *
 * <p>전이 규칙(보수적):
 * <ul>
 *   <li>{@code payment.approved}: pending → paid, 항목별 active entitlement 생성</li>
 *   <li>{@code payment.cancelled}: pending → cancelled / paid → refunded + 전항목 회수</li>
 *   <li>{@code payment.partially_cancelled}: paid 주문의 지정 항목만 회수.
 *       전항목 회수 시 주문은 refunded. 결제 전 부분취소는 미정 정책으로 거부</li>
 * </ul>
 *
 * <p>eventId는 {@code processed_event} PK로 멱등 처리되며, 불법/역순 전이도
 * result='rejected'로 기록해 재전송 시 동일 결과를 돌려준다.
 */
@Service
public class PaymentEventService {

    /** 데모 기본값 — 다운로드 5회, 승인 후 최소 30일 */
    static final int MAX_DOWNLOADS = 5;
    static final int ENTITLEMENT_DAYS = 30;
    private static final Instant DEMO_DOWNLOAD_DEADLINE =
            Instant.parse("2026-10-31T15:00:00Z"); // 11월 1일 00:00 KST

    static Instant entitlementExpiry(Instant approvedAt) {
        Instant normalExpiry = approvedAt.plus(ENTITLEMENT_DAYS, ChronoUnit.DAYS);
        return normalExpiry.isBefore(DEMO_DOWNLOAD_DEADLINE)
                ? DEMO_DOWNLOAD_DEADLINE : normalExpiry;
    }

    public record Request(String eventId, String type, Long orderId,
                          List<Long> orderItemIds) {}

    public record EventResult(String eventId, String type, String result,
                              Long orderId, String orderStatus, String detail) {
        public boolean applied() {
            return "applied".equals(result);
        }
    }

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;

    public PaymentEventService(JdbcTemplate jdbc,
                               PlatformTransactionManager txManager) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(txManager);
    }

    public EventResult handle(Request req) {
        EventResult existing = req.eventId() != null
                ? findProcessed(req.eventId()) : null;
        if (existing != null) {
            // 동일 eventId인데 페이로드가 다르면 첫 결과를 그대로 돌려주면
            // 불일치를 은닉한다 — 거부로 드러낸다
            if (!java.util.Objects.equals(existing.type(), req.type())
                    || !java.util.Objects.equals(existing.orderId(), req.orderId())) {
                return new EventResult(req.eventId(), req.type(), "rejected",
                        req.orderId(), existing.orderStatus(),
                        "동일 eventId의 페이로드 불일치");
            }
            return existing;
        }
        try {
            return tx.execute(s -> apply(req));
        } catch (DuplicateKeyException e) {
            // 동일 eventId가 동시에 처리됨 — 승자 커밋을 기다려 그 기록을 반환
            for (int i = 0; i < 5; i++) {
                EventResult r = findProcessed(req.eventId());
                if (r != null) {
                    return r;
                }
                try {
                    Thread.sleep(50);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            return new EventResult(req.eventId(), req.type(), "rejected",
                    req.orderId(), null, "동시 처리 경합 — 재조회 실패");
        }
    }

    private EventResult findProcessed(String eventId) {
        var rows = jdbc.queryForList(
                "SELECT event_id, event_type, order_id, order_status, result, detail "
                        + "FROM processed_event WHERE event_id = ?",
                eventId);
        if (rows.isEmpty()) {
            return null;
        }
        var r = rows.get(0);
        return new EventResult((String) r.get("event_id"),
                (String) r.get("event_type"), (String) r.get("result"),
                (Long) r.get("order_id"), (String) r.get("order_status"),
                (String) r.get("detail"));
    }

    private EventResult apply(Request req) {
        if (req.eventId() == null || req.eventId().isBlank()) {
            // eventId 없이는 processed_event에 기록조차 못 한다 — 기록 없이 거부
            return new EventResult(null, req.type(), "rejected",
                    req.orderId(), null, "eventId 누락");
        }
        // event_type은 NOT NULL — 타입 미지정 이벤트도 'unknown'으로 감사 기록
        String eventType = req.type() == null ? "unknown" : req.type();
        if (!List.of("payment.approved", "payment.cancelled",
                "payment.partially_cancelled").contains(eventType)) {
            return record(req, eventType, req.orderId(), null, "rejected",
                    "지원하지 않는 이벤트 타입: " + req.type());
        }
        if (req.orderId() == null) {
            return record(req, eventType, null, null, "rejected", "orderId 누락");
        }
        var orders = jdbc.queryForList(
                "SELECT status FROM orders WHERE id = ? FOR UPDATE",
                String.class, req.orderId());
        if (orders.isEmpty()) {
            return record(req, eventType, req.orderId(), null, "rejected",
                    "주문 없음: " + req.orderId());
        }
        String status = orders.get(0);

        return switch (eventType) {
            case "payment.approved" -> approve(req, status);
            case "payment.cancelled" -> cancel(req, status);
            default -> partialCancel(req, status);
        };
    }

    private EventResult approve(Request req, String status) {
        if (!"pending".equals(status)) {
            return record(req, req.type(), req.orderId(), status, "rejected",
                    "승인은 pending 주문만 가능 (현재: " + status + ")");
        }
        jdbc.update("UPDATE orders SET status = 'paid' WHERE id = ?", req.orderId());
        List<Long> itemIds = jdbc.queryForList(
                "SELECT id FROM order_item WHERE order_id = ? ORDER BY id",
                Long.class, req.orderId());
        var expiresAt = Timestamp.from(entitlementExpiry(Instant.now()));
        for (Long itemId : itemIds) {
            jdbc.update("INSERT INTO entitlement"
                            + "(order_item_id, status, expires_at, max_downloads) "
                            + "VALUES (?, 'active', ?, ?) "
                            + "ON CONFLICT (order_item_id) DO UPDATE SET "
                            + "status = 'active', expires_at = EXCLUDED.expires_at, "
                            + "revoked_at = NULL",
                    itemId, expiresAt, MAX_DOWNLOADS);
        }
        return record(req, req.type(), req.orderId(), "paid", "applied",
                "권한 생성 " + itemIds.size() + "건");
    }

    private EventResult cancel(Request req, String status) {
        switch (status) {
            case "pending" -> {
                jdbc.update("UPDATE orders SET status = 'cancelled' WHERE id = ?",
                        req.orderId());
                return record(req, req.type(), req.orderId(), "cancelled",
                        "applied", "결제 전 취소");
            }
            case "paid" -> {
                int revoked = revokeItems(jdbc.queryForList(
                        "SELECT id FROM order_item WHERE order_id = ?",
                        Long.class, req.orderId()));
                jdbc.update("UPDATE orders SET status = 'refunded' WHERE id = ?",
                        req.orderId());
                return record(req, req.type(), req.orderId(), "refunded",
                        "applied", "전체 환불, 회수 " + revoked + "건");
            }
            default -> {
                return record(req, req.type(), req.orderId(), status,
                        "rejected", "환불 불가 상태: " + status);
            }
        }
    }

    private EventResult partialCancel(Request req, String status) {
        if (!"paid".equals(status)) {
            return record(req, req.type(), req.orderId(), status, "rejected",
                    "부분취소는 paid 주문만 가능 (현재: " + status + ") — 미정 정책 보류");
        }
        List<Long> targets = req.orderItemIds();
        if (targets == null || targets.isEmpty()) {
            return record(req, req.type(), req.orderId(), status, "rejected",
                    "부분취소 대상 항목 없음");
        }
        String placeholders = String.join(", ",
                java.util.Collections.nCopies(targets.size(), "?"));
        var args = new java.util.ArrayList<Object>();
        args.add(req.orderId());
        args.addAll(targets);
        int owned = jdbc.queryForObject(
                "SELECT count(*) FROM order_item WHERE order_id = ? AND id IN ("
                        + placeholders + ")",
                Integer.class, args.toArray());
        if (owned != targets.size()) {
            return record(req, req.type(), req.orderId(), status, "rejected",
                    "주문에 속하지 않는 항목 포함");
        }
        int revoked = revokeItems(targets);
        if (revoked == 0) {
            return record(req, req.type(), req.orderId(), status, "rejected",
                    "회수 가능한 active 권한 없음");
        }
        // 아직 환불되지 않은 항목(revoked 아님 또는 entitlement 없음)이 남았는지
        int remaining = jdbc.queryForObject(
                "SELECT count(*) FROM order_item oi LEFT JOIN entitlement e "
                        + "ON e.order_item_id = oi.id WHERE oi.order_id = ? "
                        + "AND (e.status IS NULL OR e.status <> 'revoked')",
                Integer.class, req.orderId());
        String newStatus = remaining == 0 ? "refunded" : "paid";
        if (remaining == 0) {
            jdbc.update("UPDATE orders SET status = 'refunded' WHERE id = ?",
                    req.orderId());
        }
        return record(req, req.type(), req.orderId(), newStatus, "applied",
                "부분 회수 " + revoked + "건, 미환불 항목 " + remaining + "건");
    }

    private int revokeItems(List<Long> orderItemIds) {
        int count = 0;
        for (Long itemId : orderItemIds) {
            count += jdbc.update(
                    "UPDATE entitlement SET status = 'revoked', "
                            + "revoked_at = now() WHERE order_item_id = ? "
                            + "AND status = 'active'", itemId);
        }
        return count;
    }

    private EventResult record(Request req, String eventType, Long orderId,
                               String orderStatus, String result, String detail) {
        jdbc.update("INSERT INTO processed_event"
                        + "(event_id, event_type, order_id, order_status, result, detail) "
                        + "VALUES (?, ?, ?, ?, ?, ?)",
                req.eventId(), eventType, orderId, orderStatus, result, detail);
        return new EventResult(req.eventId(), eventType, result, orderId,
                orderStatus, detail);
    }
}
