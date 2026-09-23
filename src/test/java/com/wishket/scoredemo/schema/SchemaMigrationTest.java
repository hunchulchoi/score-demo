package com.wishket.scoredemo.schema;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers(disabledWithoutDocker = true)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class SchemaMigrationTest {

    @Container
    static PostgreSQLContainer<?> pg = new PostgreSQLContainer<>("postgres:17-alpine");

    static JdbcTemplate jdbc;
    static Flyway flyway;
    static final AtomicInteger seq = new AtomicInteger();

    static final List<String> TABLES = List.of(
            "orders", "order_item", "asset", "entitlement",
            "watermarked_copy", "download_attempt", "processed_event");

    @BeforeAll
    static void migrate() {
        var ds = new DriverManagerDataSource(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword());
        jdbc = new JdbcTemplate(ds);
        flyway = Flyway.configure()
                .dataSource(ds)
                .cleanDisabled(false)
                .load();
        flyway.migrate();
    }

    private long newOrder() {
        return jdbc.queryForObject(
                "INSERT INTO orders(buyer_id, status) VALUES (?, 'paid') RETURNING id",
                Long.class, "buyer-" + seq.incrementAndGet());
    }

    private String newProduct() {
        return "prod-" + seq.incrementAndGet();
    }

    private long newOrderItem(long orderId, String productId) {
        return jdbc.queryForObject(
                "INSERT INTO order_item(order_id, product_id) VALUES (?, ?) RETURNING id",
                Long.class, orderId, productId);
    }

    private void newAsset(String productId, int version) {
        jdbc.update("INSERT INTO asset(product_id, original_key, version, checksum) "
                        + "VALUES (?, ?, ?, 'sha')",
                productId, "originals/" + UUID.randomUUID() + ".pdf", version);
    }

    private long newEntitlement(long orderItemId) {
        return jdbc.queryForObject(
                "INSERT INTO entitlement(order_item_id, status, max_downloads) "
                        + "VALUES (?, 'active', 5) RETURNING id",
                Long.class, orderItemId);
    }

    private void newCopy(long orderItemId, String productId, int assetVersion, String objectKey) {
        jdbc.update("INSERT INTO watermarked_copy(order_item_id, product_id, asset_version, "
                        + "object_key, checksum) VALUES (?, ?, ?, ?, 'sha')",
                orderItemId, productId, assetVersion, objectKey);
    }

    private String key() {
        return "copies/" + UUID.randomUUID() + ".pdf";
    }

    @Test
    @Order(1)
    void allTablesAndAuditIndexExistAfterMigration() {
        Integer found = jdbc.queryForObject(
                "SELECT count(*) FROM information_schema.tables "
                        + "WHERE table_schema = 'public' AND table_name = ANY(?)",
                Integer.class, (Object) TABLES.toArray(new String[0]));
        assertThat(found).isEqualTo(TABLES.size());
        Integer idx = jdbc.queryForObject(
                "SELECT count(*) FROM pg_indexes WHERE indexname = 'idx_download_attempt_entitlement'",
                Integer.class);
        assertThat(idx).isEqualTo(1);
    }

    @Test
    @Order(2)
    void watermarkedCopyIsUniquePerOrderItemAndAssetVersion() {
        String product = newProduct();
        long item = newOrderItem(newOrder(), product);
        newAsset(product, 1);
        newCopy(item, product, 1, key());
        assertThatThrownBy(() -> newCopy(item, product, 1, key()))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    @Order(3)
    void watermarkedCopyObjectKeyIsUnique() {
        String key = key();
        String p1 = newProduct();
        String p2 = newProduct();
        newAsset(p1, 1);
        newAsset(p2, 2);
        newCopy(newOrderItem(newOrder(), p1), p1, 1, key);
        assertThatThrownBy(() -> newCopy(newOrderItem(newOrder(), p2), p2, 2, key))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    @Order(4)
    void copyMustReferenceExistingAssetVersion() {
        String product = newProduct();
        long item = newOrderItem(newOrder(), product);
        // asset(prod, 9)는 없으므로 복합 FK 위반
        assertThatThrownBy(() -> newCopy(item, product, 9, key()))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    @Order(5)
    void copyProductMustMatchOrderItemProduct() {
        String itemProduct = newProduct();
        String otherProduct = newProduct();
        long item = newOrderItem(newOrder(), itemProduct);
        newAsset(otherProduct, 1);
        // 다른 상품의 asset 버전을 참조 → 상품 불일치 복합 FK 위반
        assertThatThrownBy(() -> newCopy(item, otherProduct, 1, key()))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    @Order(6)
    void invalidWatermarkedCopyStatusIsRejected() {
        String product = newProduct();
        long item = newOrderItem(newOrder(), product);
        newAsset(product, 1);
        assertThatThrownBy(() -> jdbc.update(
                "INSERT INTO watermarked_copy(order_item_id, product_id, asset_version, "
                        + "object_key, checksum, status) VALUES (?, ?, 1, ?, 'sha', 'bogus')",
                item, product, key()))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    @Order(7)
    void invalidOrderStatusIsRejected() {
        assertThatThrownBy(() -> jdbc.update(
                "INSERT INTO orders(buyer_id, status) VALUES ('buyer-x', 'bogus')"))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    @Order(8)
    void buyerIdMustBeSyntheticAccountId() {
        assertThatThrownBy(() -> jdbc.update(
                "INSERT INTO orders(buyer_id, status) VALUES ('kim@example.com', 'paid')"))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update(
                "INSERT INTO orders(buyer_id, status) VALUES ('Real Name', 'paid')"))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    @Order(9)
    void orderItemIsUniquePerOrderAndProduct() {
        long order = newOrder();
        String product = newProduct();
        jdbc.update("INSERT INTO order_item(order_id, product_id) VALUES (?, ?)", order, product);
        assertThatThrownBy(() -> jdbc.update(
                "INSERT INTO order_item(order_id, product_id) VALUES (?, ?)", order, product))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    @Order(10)
    void entitlementIsUniquePerOrderItem() {
        long item = newOrderItem(newOrder(), newProduct());
        newEntitlement(item);
        assertThatThrownBy(() -> newEntitlement(item))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    @Order(11)
    void negativeDownloadCountIsRejected() {
        long item = newOrderItem(newOrder(), newProduct());
        assertThatThrownBy(() -> jdbc.update(
                "INSERT INTO entitlement(order_item_id, status, max_downloads, download_count) "
                        + "VALUES (?, 'active', 5, -1)", item))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    @Order(12)
    void downloadCountCannotExceedMaxDownloads() {
        long item = newOrderItem(newOrder(), newProduct());
        assertThatThrownBy(() -> jdbc.update(
                "INSERT INTO entitlement(order_item_id, status, max_downloads, download_count) "
                        + "VALUES (?, 'active', 3, 4)", item))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    @Order(13)
    void negativeMaxDownloadsIsRejected() {
        long item = newOrderItem(newOrder(), newProduct());
        assertThatThrownBy(() -> jdbc.update(
                "INSERT INTO entitlement(order_item_id, status, max_downloads) "
                        + "VALUES (?, 'active', -1)", item))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    @Order(14)
    void invalidEntitlementStatusIsRejected() {
        long item = newOrderItem(newOrder(), newProduct());
        assertThatThrownBy(() -> jdbc.update(
                "INSERT INTO entitlement(order_item_id, status, max_downloads) "
                        + "VALUES (?, 'bogus', 5)", item))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    @Order(15)
    void foreignKeyViolationsAreRejected() {
        assertThatThrownBy(() -> jdbc.update(
                "INSERT INTO order_item(order_id, product_id) VALUES (999999, 'prod-x')"))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update(
                "INSERT INTO entitlement(order_item_id, status, max_downloads) "
                        + "VALUES (999999, 'active', 5)"))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update(
                "INSERT INTO download_attempt(entitlement_id, decision) VALUES (999999, 'allowed')"))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    @Order(16)
    void invalidDownloadDecisionIsRejected() {
        long entitlement = newEntitlement(newOrderItem(newOrder(), newProduct()));
        assertThatThrownBy(() -> jdbc.update(
                "INSERT INTO download_attempt(entitlement_id, decision) VALUES (?, 'bogus')",
                entitlement))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    @Order(17)
    void processedEventIdIsUnique() {
        String id = "evt-" + UUID.randomUUID();
        jdbc.update("INSERT INTO processed_event(event_id, event_type) VALUES (?, 'payment.confirmed')", id);
        assertThatThrownBy(() -> jdbc.update(
                "INSERT INTO processed_event(event_id, event_type) VALUES (?, 'payment.confirmed')", id))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    @Order(18)
    void processedEventResultColumnsExistWithCheck() {
        // V2: order_id/order_status/result/detail + result CHECK
        jdbc.update("INSERT INTO processed_event"
                + "(event_id, event_type, order_id, order_status, result, detail) "
                + "VALUES (?, 'payment.approved', 1, 'paid', 'rejected', '사유')",
                "evt-v2-" + UUID.randomUUID());
        assertThatThrownBy(() -> jdbc.update(
                "INSERT INTO processed_event(event_id, event_type, result) "
                        + "VALUES (?, 'payment.approved', 'bogus')",
                "evt-v2-" + UUID.randomUUID()))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    @Order(19)
    void assetIsUniquePerProductAndVersion() {
        String product = newProduct();
        newAsset(product, 1);
        assertThatThrownBy(() -> jdbc.update(
                "INSERT INTO asset(product_id, original_key, version, checksum) "
                        + "VALUES (?, ?, 1, 'sha')", product, "originals/" + UUID.randomUUID() + ".pdf"))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    @Order(99)
    void migrationReappliesCleanlyAfterRollback() {
        flyway.clean();
        flyway.migrate();
        Integer found = jdbc.queryForObject(
                "SELECT count(*) FROM information_schema.tables "
                        + "WHERE table_schema = 'public' AND table_name = ANY(?)",
                Integer.class, (Object) TABLES.toArray(new String[0]));
        assertThat(found).isEqualTo(TABLES.size());
    }
}
