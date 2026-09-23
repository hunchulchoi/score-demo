-- M4-2 리뷰 반영: 비노출(hidden)과 실제 삭제(deleted)를 구분하고,
-- 하나의 product_no가 두 외부키에 매핑되는 것을 막는다.

ALTER TABLE cafe24_product_map
    DROP CONSTRAINT cafe24_product_map_status_check,
    ADD CONSTRAINT cafe24_product_map_status_check
        CHECK (status IN ('registered', 'updated', 'unchanged',
                          'deleted', 'hidden', 'failed')),
    ADD CONSTRAINT uq_cafe24_product_no UNIQUE (product_no);
