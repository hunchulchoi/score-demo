-- 결제 승인으로 발급된 기존 active 권한만 2026-10-31 23:59:59 KST까지 연장한다.
-- 시드로 심은 만료 시연 주문에는 적용하지 않는다.
UPDATE entitlement e
SET expires_at = TIMESTAMPTZ '2026-10-31 15:00:00+00'
FROM order_item i
WHERE i.id = e.order_item_id
  AND e.status = 'active'
  AND e.expires_at < TIMESTAMPTZ '2026-10-31 15:00:00+00'
  AND EXISTS (
      SELECT 1 FROM processed_event p
      WHERE p.order_id = i.order_id
        AND p.event_type = 'payment.approved'
        AND p.result = 'applied'
  );
