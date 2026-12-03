package com.msa.ai.domain.campaign.service.impl;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.msa.ai.domain.behavior.dto.request.BehaviorRequest;
import com.msa.ai.domain.behavior.service.BehaviorService;
import com.msa.ai.domain.campaign.service.*;
import com.msa.ai.domain.personalization.dto.response.PersonalizationMessages.Published;
import com.msa.ai.domain.personalization.service.*;

import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.*;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.*;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import tools.jackson.databind.json.JsonMapper;

import java.time.*;
import java.util.*;
import java.util.concurrent.*;

/** 실제 PostgreSQL에서 수집과 규칙 및 두 복제본의 결정 경쟁을 검증합니다. */
@SpringBootTest(
        properties = {
            "spring.flyway.enabled=true",
            "spring.jpa.hibernate.ddl-auto=validate",
            "ai.behavior.enabled=true",
            "ai.campaign.mode=DEMO",
            "ai.campaign.demo-account-ids=11111111-1111-1111-1111-111111111111,22222222-2222-2222-2222-222222222222"
        })
@ActiveProfiles("test")
@AutoConfigureMockMvc
@Import(CampaignIntegrationTest.TimeConfig.class)
class CampaignIntegrationTest {
    static final org.testcontainers.postgresql.PostgreSQLContainer DB =
            new org.testcontainers.postgresql.PostgreSQLContainer("postgres:17-alpine");

    static {
        DB.start();
    }

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", DB::getJdbcUrl);
        r.add("spring.datasource.username", DB::getUsername);
        r.add("spring.datasource.password", DB::getPassword);
    }

    static final UUID A = UUID.fromString("11111111-1111-1111-1111-111111111111");
    static final UUID B = UUID.fromString("22222222-2222-2222-2222-222222222222");

    @TestConfiguration
    static class TimeConfig {
        @Bean
        @Primary
        MutableClock mutableClock() {
            return new MutableClock();
        }
    }

    static class MutableClock extends Clock {
        Instant now = Instant.parse("2026-11-25T03:00:00Z");

        public Instant instant() {
            return now;
        }

        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        public Clock withZone(ZoneId z) {
            return Clock.fixed(now, z);
        }
    }

    @Autowired BehaviorService behavior;
    @Autowired AnalyticsIdentityService identities;
    @Autowired RecommendationService products;
    @Autowired CampaignStore store;
    @Autowired JdbcTemplate db;
    @Autowired JsonMapper json;
    @Autowired MutableClock clock;
    @Autowired MockMvc mvc;
    @MockitoBean CampaignWorker background;

    @BeforeEach
    void setup() {
        db.execute(
                "truncate"
                    + " ai.behavior_events,ai.behavior_daily_counters,ai.campaign_decisions,ai.campaign_daily_counters,ai.outbox_events,ai.category_interests,ai.analytics_identities,ai.recommendation_candidates,ai.published_products"
                    + " cascade");
        db.execute(
                "update ai.campaign_rules set"
                        + " lease_token=null,lease_until=null,next_run_at='2000-01-01'");
        clock.now = Instant.parse("2026-11-25T03:00:00Z");
        identities.enroll(A);
        identities.enroll(B);
    }

    UUID product(String category, Instant published, Instant starts) {
        UUID id = UUID.randomUUID();
        products.accept(
                new Published(
                        UUID.randomUUID(),
                        1,
                        id,
                        UUID.randomUUID(),
                        "찾던 한정판",
                        category,
                        category,
                        published,
                        starts,
                        clock.instant().plusSeconds(86400)));
        return id;
    }

    void event(UUID a, String name, UUID p, Instant occurred) {
        UUID analytics = identities.get(a).analyticsId();
        db.update(
                "insert into"
                    + " ai.behavior_events(id,account_id,analytics_id,name,product_id,source,occurred_at,received_at)"
                    + " values(?,?,?,?,?,'SERVER',?,?)",
                UUID.randomUUID(),
                a,
                analytics,
                name,
                p,
                java.sql.Timestamp.from(occurred),
                java.sql.Timestamp.from(clock.instant()));
    }

    @Test
    void behaviorDeduplicatesNormalizesRetainsAndCascadesOnWithdrawal() {
        var e =
                new BehaviorRequest.Event(
                        UUID.randomUUID(),
                        "search",
                        clock.instant(),
                        null,
                        "  HELLO   World  ",
                        null,
                        null,
                        null);
        var request = new BehaviorRequest(List.of(e));
        behavior.collect(A, request);
        behavior.collect(A, request);
        assertThat(db.queryForObject("select count(*) from ai.behavior_events", Integer.class))
                .isEqualTo(1);
        assertThat(db.queryForObject("select search_term from ai.behavior_events", String.class))
                .isEqualTo("hello world");
        assertThat(db.queryForObject("select count from ai.behavior_daily_counters", Integer.class))
                .isEqualTo(1);
        identities.withdraw(A);
        assertThat(db.queryForObject("select count(*) from ai.behavior_events", Integer.class))
                .isZero();
        behavior.collect(A, request);
        assertThat(db.queryForObject("select count(*) from ai.behavior_events", Integer.class))
                .isZero();
    }

    @Test
    void dailyCollectionCapAndThirtyDayPurge() {
        db.update(
                "insert into ai.behavior_daily_counters values(?,?,2000)",
                A,
                LocalDate.of(2026, 11, 25));
        behavior.collect(
                A,
                new BehaviorRequest(
                        List.of(
                                new BehaviorRequest.Event(
                                        UUID.randomUUID(),
                                        "view_item",
                                        clock.instant(),
                                        UUID.randomUUID(),
                                        null,
                                        null,
                                        null,
                                        null))));
        assertThat(db.queryForObject("select count(*) from ai.behavior_events", Integer.class))
                .isZero();
        event(B, "search", null, clock.instant().minus(Duration.ofDays(31)));
        behavior.purge();
        assertThat(db.queryForObject("select count(*) from ai.behavior_events", Integer.class))
                .isZero();
    }

    @Test
    void allSixRulesAndDemoAllowlistAreEvaluated() {
        Instant now = clock.instant();
        UUID sale = product("sale", now.minusSeconds(3600), now.minusSeconds(60));
        event(A, "add_to_wishlist", sale, now.minusSeconds(120));
        UUID abandoned = product("abandon", now.minusSeconds(7200), now.minusSeconds(3600));
        event(A, "begin_checkout", abandoned, now.minusSeconds(900));
        event(A, "checkout_abandoned", abandoned, now.minusSeconds(600));
        UUID repeated = product("repeat", now.minusSeconds(7200), now.minusSeconds(3600));
        event(A, "view_item", repeated, now.minusSeconds(120));
        event(A, "view_item", repeated, now.minusSeconds(60));
        UUID old = product("similar", now.minusSeconds(7200), now.minusSeconds(3600));
        event(A, "sold_out_view", old, now.minusSeconds(600));
        product("similar", now.minusSeconds(300), now.minusSeconds(60));
        event(A, "search", null, now.minusSeconds(600));
        db.update("update ai.behavior_events set search_term='찾던' where name='search'");
        product("search", now.minusSeconds(300), now.plusSeconds(3600));
        UUID viewed = product("category", now.minusSeconds(7200), now.minusSeconds(3600));
        event(B, "view_item", viewed, now.minusSeconds(600));
        product("category", now.minusSeconds(300), now.plusSeconds(3600));
        UUID outsider = UUID.randomUUID();
        identities.enroll(outsider);
        event(outsider, "add_to_wishlist", sale, now.minusSeconds(120));
        UUID token = store.claim();
        var seen = new HashSet<String>();
        for (int tick = 0; tick < 6; tick++) {
            var audience = store.candidates(token);
            assertThat(audience).noneMatch(c -> c.accountId().equals(outsider));
            for (var candidate : audience) {
                seen.add(candidate.ruleCode());
                store.emit(token, candidate);
            }
            store.complete(token);
            clock.now = clock.now.plusSeconds(121);
            token = store.claim();
        }
        assertThat(seen)
                .contains(
                        "SALE_OPEN",
                        "CHECKOUT_ABANDON",
                        "SOLD_OUT_SIMILAR",
                        "CATEGORY_NEW",
                        "REPEAT_VIEW",
                        "SEARCH_MATCH");
    }

    @Test
    void demoTickHasOneDecisionAndConcurrentEmitProducesOneOutbox() throws Exception {
        Instant now = clock.instant();
        UUID p = product("sale", now.minusSeconds(3600), now.minusSeconds(60));
        event(A, "add_to_wishlist", p, now.minusSeconds(120));
        UUID p2 = product("second", now.minusSeconds(3600), now.minusSeconds(60));
        event(A, "add_to_wishlist", p2, now.minusSeconds(120));
        UUID token = store.claim();
        assertThat(store.claim()).isNull();
        var targets = store.candidates(token);
        try (var executor = Executors.newFixedThreadPool(4)) {
            var tasks = new ArrayList<Callable<Boolean>>();
            for (int i = 0; i < 8; i++) tasks.add(() -> store.emit(token, targets.getFirst()));
            for (var result : executor.invokeAll(tasks)) result.get();
        }
        assertThat(store.emit(token, targets.getLast())).isFalse();
        assertThat(db.queryForObject("select count(*) from ai.outbox_events", Integer.class))
                .isEqualTo(1);
        assertThat(db.queryForObject("select count from ai.campaign_daily_counters", Integer.class))
                .isEqualTo(1);
        var payload =
                json.readTree(
                        db.queryForObject("select payload from ai.outbox_events", String.class));
        assertThat(payload.path("type").asText()).isEqualTo("CAMPAIGN_TARGET");
        assertThat(db.queryForObject("select partition_key from ai.outbox_events", String.class))
                .isEqualTo(A.toString());
        store.complete(token);
        clock.now = now.plusSeconds(121);
        UUID second = store.claim();
        assertThat(store.emit(token, targets.getLast())).isFalse();
        assertThat(store.emit(second, store.candidates(second).getFirst())).isTrue();
    }

    @Test
    void exhaustedDemoCounterDoesNotCreateDecisionOrOutbox() {
        UUID p =
                product(
                        "sale",
                        clock.instant().minusSeconds(3600),
                        clock.instant().minusSeconds(60));
        event(A, "add_to_wishlist", p, clock.instant().minusSeconds(120));
        UUID token = store.claim();
        var candidate = store.candidates(token).getFirst();
        db.update(
                "insert into ai.campaign_daily_counters values(?,?,20)",
                A,
                LocalDate.of(2026, 11, 25));
        assertThat(store.emit(token, candidate)).isFalse();
        assertThat(store.candidates(token)).isEmpty();
        assertThat(db.queryForObject("select count(*) from ai.outbox_events", Integer.class))
                .isZero();
    }

    @Test
    void collectionApiRequiresBuyerAndIgnoresUnconsentedAccount() throws Exception {
        String body =
                json.writeValueAsString(
                        new BehaviorRequest(
                                List.of(
                                        new BehaviorRequest.Event(
                                                UUID.randomUUID(),
                                                "search",
                                                clock.instant(),
                                                null,
                                                "term",
                                                null,
                                                null,
                                                null))));
        mvc.perform(post("/api/v1/ai/events").contentType("application/json").content(body))
                .andExpect(status().isUnauthorized());
        mvc.perform(
                        post("/api/v1/ai/events")
                                .with(
                                        jwt().jwt(j -> j.subject(UUID.randomUUID().toString()))
                                                .authorities(
                                                        new SimpleGrantedAuthority("ROLE_BUYER")))
                                .contentType("application/json")
                                .content(body))
                .andExpect(status().isAccepted())
                .andExpect(header().string("Cache-Control", "no-store"));
        assertThat(db.queryForObject("select count(*) from ai.behavior_events", Integer.class))
                .isZero();
    }

    @Autowired com.msa.ai.domain.campaign.repository.CampaignRepository campaignRows;

    @Autowired
    com.msa.ai.domain.personalization.repository.AnalyticsIdentityRepository identityRows;

    @Autowired com.msa.ai.domain.outbox.repository.OutboxEventRepository outboxRows;
    @Autowired org.springframework.transaction.support.TransactionTemplate tx;

    @ParameterizedTest
    @CsvSource({
        "DEMO,-1,true",
        "DEMO,0,true",
        "DEMO,1,false",
        "NORMAL,-1,true",
        "NORMAL,0,true",
        "NORMAL,1,false"
    })
    void soldOutSimilarUsesPublicationBeforeSaleStarts(String mode, int offset, boolean expected) {
        clock.now = Instant.parse("2026-11-25T01:00:00Z");
        Instant published = clock.instant().minusSeconds(300);
        UUID old = product("similar", published.minusSeconds(3600), published.minusSeconds(1800));
        UUID upcoming = product("similar", published, clock.instant().plusSeconds(3600));
        event(A, "sold_out_view", old, published.plusSeconds(offset));
        var selected = campaign(mode);
        UUID token = tx.execute(status -> selected.claim());
        var targets = tx.execute(status -> selected.candidates(token));
        assertThat(targets).hasSize(expected ? 1 : 0);
        if (expected) {
            var target = targets.getFirst();
            assertThat(target.product().productId()).isEqualTo(upcoming);
            assertThat(target.ruleCode()).isEqualTo("SOLD_OUT_SIMILAR");
            assertThat(target.product().startsAt()).isAfter(clock.instant());
            assertThat(tx.<Boolean>execute(status -> selected.emit(token, target))).isTrue();
            assertThat(tx.<Boolean>execute(status -> selected.emit(token, target))).isFalse();
            assertThat(
                            tx
                                    .<List<
                                                    com.msa.ai.domain.campaign.dto.response
                                                            .CampaignCandidate>>
                                            execute(status -> selected.candidates(token)))
                    .isEmpty();
            assertThat(db.queryForObject("select count(*) from ai.outbox_events", Integer.class))
                    .isEqualTo(1);
        }
    }

    @ParameterizedTest
    @CsvSource({"DEMO", "NORMAL"})
    void soldOutSimilarSkipsEndedAndMissingPublication(String mode) {
        clock.now = Instant.parse("2026-11-25T01:00:00Z");
        Instant published = clock.instant().minusSeconds(300);
        UUID old = product("similar", published.minusSeconds(3600), published.minusSeconds(1800));
        event(A, "sold_out_view", old, published);
        UUID ended = product("similar", published, published);
        UUID missing = product("similar", published, clock.instant().plusSeconds(3600));
        UUID upcoming = product("similar", published, clock.instant().plusSeconds(3600));
        db.update(
                "update ai.published_products set payload=(cast(payload as jsonb) ||"
                    + " jsonb_build_object('endsAt', cast(? as text)))::text where product_id=?",
                clock.instant().toString(),
                ended);
        db.update(
                "update ai.published_products set payload=(cast(payload as"
                        + " jsonb)-'publishedAt')::text where product_id=?",
                missing);
        var selected = campaign(mode);
        UUID token = tx.execute(status -> selected.claim());
        var targets = tx.execute(status -> selected.candidates(token));
        assertThat(targets).extracting(c -> c.product().productId()).containsExactly(upcoming);
    }

    @ParameterizedTest
    @CsvSource({"DEMO", "NORMAL"})
    void soldOutSimilarWinsCategoryNewAndRetainsDailySchedule(String mode) {
        clock.now = Instant.parse("2026-11-25T01:00:00Z");
        Instant published = clock.instant().minusSeconds(300);
        UUID old = product("similar", published.minusSeconds(3600), published.minusSeconds(1800));
        UUID upcoming = product("similar", published, clock.instant().plusSeconds(3600));
        event(A, "sold_out_view", old, published);
        event(A, "view_item", old, published);
        UUID batch = UUID.randomUUID();
        db.update(
                "insert into ai.ga_sync_state(id,active_batch_id,completed_through)"
                    + " values('ga4',?,?) on conflict(id) do update set"
                    + " active_batch_id=excluded.active_batch_id,completed_through=excluded.completed_through",
                batch,
                LocalDate.of(2026, 11, 25));
        db.update(
                "insert into"
                    + " ai.category_interests(id,batch_id,identity_account_id,analytics_id,category_name,views)"
                    + " values(?,?,?,?,?,1)",
                UUID.randomUUID(),
                batch,
                A,
                identities.get(A).analyticsId(),
                "similar");
        var selected = campaign(mode);
        UUID token = tx.execute(status -> selected.claim());
        var targets = tx.execute(status -> selected.candidates(token));
        assertThat(targets)
                .anyMatch(
                        c ->
                                c.product().productId().equals(upcoming)
                                        && c.ruleCode().equals("SOLD_OUT_SIMILAR"));
        db.update("delete from ai.behavior_events where name='sold_out_view'");
        var fallback = tx.execute(status -> selected.candidates(token));
        if ("NORMAL".equals(mode)) {
            // 일반 모드는 계정당 1건만 고르므로 같은 분류의 두 상품 중 하나만 CATEGORY_NEW 후보가 됩니다.
            assertThat(fallback)
                    .singleElement()
                    .satisfies(
                            c -> {
                                assertThat(c.ruleCode()).isEqualTo("CATEGORY_NEW");
                                assertThat(c.product().productId()).isIn(old, upcoming);
                            });
        } else {
            assertThat(fallback)
                    .anyMatch(
                            c ->
                                    c.product().productId().equals(upcoming)
                                            && c.ruleCode().equals("CATEGORY_NEW"));
        }
        tx.executeWithoutResult(status -> selected.complete(token));
        if ("NORMAL".equals(mode)) {
            assertThat(
                            db.queryForObject(
                                            "select next_run_at from ai.campaign_rules where"
                                                    + " rule_code='SOLD_OUT_SIMILAR'",
                                            java.sql.Timestamp.class)
                                    .toInstant())
                    .isEqualTo(Instant.parse("2026-11-26T01:00:00Z"));
            clock.now = clock.now.plusSeconds(600);
            UUID next = tx.execute(status -> selected.claim());
            var later = tx.execute(status -> selected.candidates(next));
            assertThat(later).isEmpty();
        }
    }

    @ParameterizedTest
    @CsvSource({"REPEAT_VIEW", "CATEGORY_NEW", "SALE_OPEN"})
    void demoCheckoutCanFollowOtherRulesAndOnlyEmitsOnce(String previous) throws Exception {
        Instant now = clock.instant();
        UUID p = product("checkout", now.minusSeconds(7200), now.minusSeconds(60));
        if ("SALE_OPEN".equals(previous)) event(A, "add_to_wishlist", p, now.minusSeconds(120));
        var published =
                json.readValue(
                        db.queryForObject(
                                "select payload from ai.published_products where product_id=?",
                                String.class,
                                p),
                        Published.class);
        UUID token = store.claim();
        assertThat(
                        store.emit(
                                token,
                                new com.msa.ai.domain.campaign.dto.response.CampaignCandidate(
                                        A, identities.get(A).analyticsId(), previous, published)))
                .isTrue();
        store.complete(token);
        clock.now = now.plusSeconds(11);
        event(A, "begin_checkout", p, now);
        event(A, "checkout_abandoned", p, now.plusSeconds(1));
        UUID next = store.claim();
        assertThat(store.claim()).isNull();
        var target = store.candidates(next).getFirst();
        assertThat(target.ruleCode()).isEqualTo("CHECKOUT_ABANDON");
        try (var executor = Executors.newFixedThreadPool(2)) {
            var results =
                    executor.invokeAll(
                            List.<Callable<Boolean>>of(
                                    () -> store.emit(next, target),
                                    () -> store.emit(next, target)));
            assertThat(List.of(results.get(0).get(), results.get(1).get()))
                    .containsExactlyInAnyOrder(true, false);
        }
        store.complete(next);
        clock.now = now.plusSeconds(22);
        event(A, "checkout_abandoned", p, clock.instant());
        UUID last = store.claim();
        assertThat(store.candidates(last)).noneMatch(c -> c.ruleCode().equals("CHECKOUT_ABANDON"));
        assertThat(store.emit(last, target)).isFalse();
        assertThat(
                        db.queryForObject(
                                "select count(*) from ai.campaign_decisions where"
                                        + " rule_code='CHECKOUT_ABANDON'",
                                Integer.class))
                .isEqualTo(1);
    }

    @Test
    void demoTenSecondTickRetainsLeaseRecoveryAndDailyCap() {
        Instant now = clock.instant();
        UUID token = store.claim();
        assertThat(store.claim()).isNull();
        assertThat(
                        db.queryForObject(
                                "select tick from ai.campaign_rules where rule_code='ALL'",
                                Long.class))
                .isEqualTo(now.getEpochSecond() / 10);
        clock.now = now.plusSeconds(109);
        assertThat(store.claim()).isNull();
        clock.now = now.plusSeconds(110);
        UUID recovered = store.claim();
        assertThat(recovered).isNotNull().isNotEqualTo(token);
        store.complete(recovered);
        assertThat(
                        db.queryForObject(
                                        "select next_run_at from ai.campaign_rules where"
                                                + " rule_code='ALL'",
                                        java.sql.Timestamp.class)
                                .toInstant())
                .isEqualTo(now.plusSeconds(120));
    }

    @Test
    void normalStillBlocksOtherRulesForTheSameProduct() {
        clock.now = Instant.parse("2026-11-25T01:00:00Z");
        Instant now = clock.instant();
        UUID p = product("checkout", now.minusSeconds(7200), now.minusSeconds(60));
        event(A, "add_to_wishlist", p, now.minusSeconds(120));
        var normal = campaign("NORMAL");
        UUID token = tx.execute(status -> normal.claim());
        var first = tx.execute(status -> normal.candidates(token)).getFirst();
        assertThat(tx.<Boolean>execute(status -> normal.emit(token, first))).isTrue();
        event(A, "begin_checkout", p, now.minusSeconds(3600));
        event(A, "checkout_abandoned", p, now.minusSeconds(1800));
        var later = tx.execute(status -> normal.candidates(token));
        assertThat(later).isEmpty();
    }

    @Test
    void normalSendsOnlyOneCouponPerAccountEveryThirtyDays() throws Exception {
        clock.now = Instant.parse("2026-11-25T01:00:00Z");
        Instant now = clock.instant();
        UUID first = product("monthly", now.minusSeconds(7200), now.minusSeconds(3600));
        UUID second = product("monthly", now.minusSeconds(7200), now.minusSeconds(3600));
        abandon(A, first, now);
        abandon(A, second, now);
        var normal = campaign("NORMAL");
        UUID token = tx.execute(status -> normal.claim());
        var targets = tx.execute(status -> normal.candidates(token));
        assertThat(targets).filteredOn(c -> c.accountId().equals(A)).hasSize(1);
        assertThat(tx.<Boolean>execute(status -> normal.emit(token, targets.getFirst()))).isTrue();
        var blocked = tx.execute(status -> normal.candidates(token));
        assertThat(blocked).noneMatch(c -> c.accountId().equals(A));
        UUID other = targets.getFirst().product().productId().equals(first) ? second : first;
        var direct =
                new com.msa.ai.domain.campaign.dto.response.CampaignCandidate(
                        A, identities.get(A).analyticsId(), "SOLD_OUT_SIMILAR", published(other));
        assertThat(tx.<Boolean>execute(status -> normal.emit(token, direct))).isFalse();
        tx.executeWithoutResult(status -> normal.complete(token));

        // 30일이 지나기 전에는 새 쿠폰 후보가 생겨도 막습니다.
        clock.now = now.plus(Duration.ofDays(29));
        Instant before = clock.instant();
        UUID early = product("monthly", before.minusSeconds(7200), before.minusSeconds(3600));
        abandon(A, early, before);
        UUID beforeToken = tx.execute(status -> normal.claim());
        assertThat(candidatesOf(normal, beforeToken))
                .noneMatch(c -> c.accountId().equals(A));
        tx.executeWithoutResult(status -> normal.complete(beforeToken));

        clock.now = now.plus(Duration.ofDays(31));
        Instant later = clock.instant();
        UUID next = product("monthly", later.minusSeconds(7200), later.minusSeconds(3600));
        abandon(A, next, later);
        UUID again = tx.execute(status -> normal.claim());
        var renewed = tx.execute(status -> normal.candidates(again));
        var target =
                renewed.stream()
                        .filter(
                                c ->
                                        c.accountId().equals(A)
                                                && c.product().productId().equals(next))
                        .findFirst()
                        .orElseThrow();
        assertThat(target.ruleCode()).isEqualTo("CHECKOUT_ABANDON");
        assertThat(tx.<Boolean>execute(status -> normal.emit(again, target))).isTrue();
    }

    @Test
    void normalSendsOnlyOneReminderPerAccountEverySevenDays() throws Exception {
        clock.now = Instant.parse("2026-11-25T01:00:00Z");
        Instant now = clock.instant();
        UUID first = product("weekly", now.minusSeconds(7200), now.minusSeconds(3600));
        UUID second = product("weekly", now.minusSeconds(7200), now.minusSeconds(3600));
        for (int i = 0; i < 3; i++) {
            event(A, "view_item", first, now.minusSeconds(i + 30));
            event(A, "view_item", second, now.minusSeconds(i + 30));
        }
        var normal = campaign("NORMAL");
        UUID token = tx.execute(status -> normal.claim());
        var targets = tx.execute(status -> normal.candidates(token));
        assertThat(targets)
                .filteredOn(c -> c.accountId().equals(A))
                .singleElement()
                .satisfies(c -> assertThat(c.ruleCode()).isEqualTo("REPEAT_VIEW"));
        assertThat(tx.<Boolean>execute(status -> normal.emit(token, targets.getFirst()))).isTrue();
        assertThat(candidatesOf(normal, token))
                .noneMatch(c -> c.accountId().equals(A));
        UUID other = targets.getFirst().product().productId().equals(first) ? second : first;
        var direct =
                new com.msa.ai.domain.campaign.dto.response.CampaignCandidate(
                        A, identities.get(A).analyticsId(), "SEARCH_MATCH", published(other));
        assertThat(tx.<Boolean>execute(status -> normal.emit(token, direct))).isFalse();
        tx.executeWithoutResult(status -> normal.complete(token));

        // 6일 뒤에는 아직 막고 8일 뒤에는 다시 보낼 수 있습니다.
        clock.now = now.plus(Duration.ofDays(6));
        Instant before = clock.instant();
        UUID early = product("weekly", before.minusSeconds(7200), before.minusSeconds(3600));
        for (int i = 0; i < 3; i++) event(A, "view_item", early, before.minusSeconds(i + 30));
        UUID beforeToken = tx.execute(status -> normal.claim());
        assertThat(candidatesOf(normal, beforeToken))
                .noneMatch(c -> c.accountId().equals(A));
        tx.executeWithoutResult(status -> normal.complete(beforeToken));

        clock.now = now.plus(Duration.ofDays(8));
        Instant later = clock.instant();
        UUID next = product("weekly", later.minusSeconds(7200), later.minusSeconds(3600));
        for (int i = 0; i < 3; i++) event(A, "view_item", next, later.minusSeconds(i + 30));
        UUID again = tx.execute(status -> normal.claim());
        var target =
                candidatesOf(normal, again).stream()
                        .filter(
                                c ->
                                        c.accountId().equals(A)
                                                && c.product().productId().equals(next))
                        .findFirst()
                        .orElseThrow();
        assertThat(target.ruleCode()).isEqualTo("REPEAT_VIEW");
        assertThat(tx.<Boolean>execute(status -> normal.emit(again, target))).isTrue();
    }

    @Test
    void normalCouponAndReminderDoNotBlockEachOther() throws Exception {
        clock.now = Instant.parse("2026-11-25T01:00:00Z");
        Instant now = clock.instant();
        UUID sale = product("both", now.minusSeconds(7200), now.minusSeconds(3600));
        UUID otherSale = product("both", now.minusSeconds(7200), now.minusSeconds(3600));
        abandon(A, sale, now);
        abandon(A, otherSale, now);
        UUID viewed = product("both", now.minusSeconds(7200), now.minusSeconds(3600));
        for (int i = 0; i < 3; i++) event(A, "view_item", viewed, now.minusSeconds(i + 30));
        var normal = campaign("NORMAL");
        UUID token = tx.execute(status -> normal.claim());
        var targets = tx.execute(status -> normal.candidates(token));
        // 쿠폰 후보가 둘이어도 쿠폰 1건과 알림 1건을 함께 고릅니다.
        assertThat(targets)
                .filteredOn(c -> c.accountId().equals(A))
                .extracting(c -> c.ruleCode())
                .containsExactlyInAnyOrder("CHECKOUT_ABANDON", "REPEAT_VIEW");
        for (var target : targets)
            assertThat(tx.<Boolean>execute(status -> normal.emit(token, target))).isTrue();
        assertThat(
                        db.queryForObject(
                                "select count(*) from ai.campaign_decisions where account_id=?",
                                Integer.class,
                                A))
                .isEqualTo(2);
        tx.executeWithoutResult(status -> normal.complete(token));

        // 쿠폰이 30일 동안 막혀 있어도 알림은 8일 뒤 다시 보낼 수 있습니다.
        clock.now = now.plus(Duration.ofDays(8));
        Instant later = clock.instant();
        UUID nextSale = product("both", later.minusSeconds(7200), later.minusSeconds(3600));
        abandon(A, nextSale, later);
        UUID nextView = product("both", later.minusSeconds(7200), later.minusSeconds(3600));
        for (int i = 0; i < 3; i++) event(A, "view_item", nextView, later.minusSeconds(i + 30));
        UUID again = tx.execute(status -> normal.claim());
        assertThat(candidatesOf(normal, again))
                .filteredOn(c -> c.accountId().equals(A))
                .singleElement()
                .satisfies(
                        c -> {
                            assertThat(c.ruleCode()).isEqualTo("REPEAT_VIEW");
                            assertThat(c.product().productId()).isEqualTo(nextView);
                        });
    }

    @Test
    void normalSendsOnlyOneSaleOpenPerAccountEverySevenDays() throws Exception {
        clock.now = Instant.parse("2026-11-25T01:00:00Z");
        Instant now = clock.instant();
        UUID first = product("opening", now.minusSeconds(7200), now.minusSeconds(60));
        UUID second = product("opening", now.minusSeconds(7200), now.minusSeconds(60));
        event(A, "add_to_wishlist", first, now.minusSeconds(120));
        event(A, "add_to_wishlist", second, now.minusSeconds(120));
        var normal = campaign("NORMAL");
        UUID token = tx.execute(status -> normal.claim());
        var open = single(candidatesOf(normal, token), A);
        assertThat(open.ruleCode()).isEqualTo("SALE_OPEN");
        assertThat(tx.<Boolean>execute(status -> normal.emit(token, open))).isTrue();
        assertThat(candidatesOf(normal, token)).noneMatch(c -> c.accountId().equals(A));
        UUID other = open.product().productId().equals(first) ? second : first;
        var direct =
                new com.msa.ai.domain.campaign.dto.response.CampaignCandidate(
                        A, identities.get(A).analyticsId(), "SALE_OPEN", published(other));
        assertThat(tx.<Boolean>execute(status -> normal.emit(token, direct))).isFalse();
        tx.executeWithoutResult(status -> normal.complete(token));

        // 6일째에는 새 판매 시작 상품이 있어도 막고 8일 뒤에는 다시 보냅니다.
        clock.now = now.plus(Duration.ofDays(6));
        Instant before = clock.instant();
        UUID early = product("opening", before.minusSeconds(7200), before.minusSeconds(60));
        event(A, "add_to_wishlist", early, before.minusSeconds(120));
        UUID beforeToken = tx.execute(status -> normal.claim());
        assertThat(candidatesOf(normal, beforeToken)).noneMatch(c -> c.accountId().equals(A));
        tx.executeWithoutResult(status -> normal.complete(beforeToken));

        clock.now = now.plus(Duration.ofDays(8));
        Instant later = clock.instant();
        UUID next = product("opening", later.minusSeconds(7200), later.minusSeconds(60));
        event(A, "add_to_wishlist", next, later.minusSeconds(120));
        UUID again = tx.execute(status -> normal.claim());
        var renewed = single(candidatesOf(normal, again), A);
        assertThat(renewed.ruleCode()).isEqualTo("SALE_OPEN");
        assertThat(renewed.product().productId()).isEqualTo(next);
        assertThat(tx.<Boolean>execute(status -> normal.emit(again, renewed))).isTrue();
    }

    @Test
    void normalSaleOpenCouponAndReminderGroupsDoNotBlockEachOther() throws Exception {
        clock.now = Instant.parse("2026-11-25T01:00:00Z");
        Instant now = clock.instant();
        UUID sale = product("groups", now.minusSeconds(7200), now.minusSeconds(60));
        event(A, "add_to_wishlist", sale, now.minusSeconds(120));
        UUID abandoned = product("groups", now.minusSeconds(7200), now.minusSeconds(3600));
        abandon(A, abandoned, now);
        UUID viewed = product("groups", now.minusSeconds(7200), now.minusSeconds(3600));
        for (int i = 0; i < 3; i++) event(A, "view_item", viewed, now.minusSeconds(i + 30));
        var normal = campaign("NORMAL");
        UUID token = tx.execute(status -> normal.claim());
        var targets = candidatesOf(normal, token);
        // 세 묶음에서 한 회차에 1건씩 모두 나갑니다.
        assertThat(targets)
                .filteredOn(c -> c.accountId().equals(A))
                .extracting(c -> c.ruleCode())
                .containsExactlyInAnyOrder("SALE_OPEN", "CHECKOUT_ABANDON", "REPEAT_VIEW");
        for (var target : targets)
            assertThat(tx.<Boolean>execute(status -> normal.emit(token, target))).isTrue();
        assertThat(
                        db.queryForObject(
                                "select count(*) from ai.campaign_decisions where account_id=?",
                                Integer.class,
                                A))
                .isEqualTo(3);
        tx.executeWithoutResult(status -> normal.complete(token));

        // 8일 뒤에는 SALE_OPEN과 알림은 다시 나가고 다른 쿠폰만 30일 제한으로 막힙니다.
        clock.now = now.plus(Duration.ofDays(8));
        Instant later = clock.instant();
        UUID nextSale = product("groups", later.minusSeconds(7200), later.minusSeconds(60));
        event(A, "add_to_wishlist", nextSale, later.minusSeconds(120));
        UUID nextAbandoned = product("groups", later.minusSeconds(7200), later.minusSeconds(3600));
        abandon(A, nextAbandoned, later);
        UUID nextView = product("groups", later.minusSeconds(7200), later.minusSeconds(3600));
        for (int i = 0; i < 3; i++) event(A, "view_item", nextView, later.minusSeconds(i + 30));
        UUID again = tx.execute(status -> normal.claim());
        assertThat(candidatesOf(normal, again))
                .filteredOn(c -> c.accountId().equals(A))
                .extracting(c -> c.ruleCode())
                .containsExactlyInAnyOrder("SALE_OPEN", "REPEAT_VIEW");
    }

    com.msa.ai.domain.campaign.dto.response.CampaignCandidate single(
            java.util.List<com.msa.ai.domain.campaign.dto.response.CampaignCandidate> all,
            UUID account) {
        var mine = all.stream().filter(c -> c.accountId().equals(account)).toList();
        assertThat(mine).hasSize(1);
        return mine.getFirst();
    }

    void abandon(UUID account, UUID product, Instant now) {
        event(account, "begin_checkout", product, now.minusSeconds(3600));
        event(account, "checkout_abandoned", product, now.minusSeconds(2400));
    }

    java.util.List<com.msa.ai.domain.campaign.dto.response.CampaignCandidate> candidatesOf(
            CampaignStore store, UUID token) {
        return tx.execute(status -> store.candidates(token));
    }

    Published published(UUID product) throws Exception {
        return json.readValue(
                db.queryForObject(
                        "select payload from ai.published_products where product_id=?",
                        String.class,
                        product),
                Published.class);
    }

    @ParameterizedTest
    @CsvSource({"DEMO,0,false", "DEMO,601,true", "NORMAL,0,true"})
    void recentUnpaidServerHoldSuppressesRepeatViewOnlyInDemo(
            String mode, int age, boolean expected) {
        clock.now = Instant.parse("2026-11-25T01:00:00Z");
        Instant now = clock.instant();
        UUID p = product("repeat", now.minusSeconds(7200), now.minusSeconds(3600));
        for (int i = 0; i < 3; i++) event(A, "view_item", p, now.minusSeconds(i + 30));
        event(A, "begin_checkout", p, now.minusSeconds(age));
        var selected = campaign(mode);
        UUID token = tx.execute(status -> selected.claim());
        var targets = tx.execute(status -> selected.candidates(token));
        assertThat(targets).hasSize(expected ? 1 : 0);
        if (expected) assertThat(targets.getFirst().ruleCode()).isEqualTo("REPEAT_VIEW");
    }

    @ParameterizedTest
    @CsvSource({
        "DEMO,true,false,true",
        "DEMO,false,false,false",
        "DEMO,true,true,false",
        "NORMAL,true,false,false"
    })
    void failedLifecycleUsesExistingAbandonmentRules(
            String mode, boolean held, boolean purchased, boolean expected) {
        Instant now = clock.instant();
        UUID p = product("checkout", now.minusSeconds(7200), now.minusSeconds(3600));
        UUID order = UUID.randomUUID();
        for (String phase :
                purchased
                        ? List.of("HELD", "FAILED", "CONFIRMED")
                        : held ? List.of("HELD", "FAILED") : List.of("FAILED")) {
            var payload = new LinkedHashMap<String, Object>();
            payload.put(
                    "eventId",
                    UUID.nameUUIDFromBytes(
                            ("ORDER_LIFECYCLE:" + order + ":" + phase)
                                    .getBytes(java.nio.charset.StandardCharsets.UTF_8)));
            payload.put("schemaVersion", 1);
            payload.put("type", "ORDER_LIFECYCLE");
            payload.put("phase", phase);
            payload.put("orderId", order);
            payload.put("buyerId", A);
            payload.put("productId", p);
            payload.put("paymentStarted", false);
            payload.put("occurredAt", now);
            behavior.lifecycle(A.toString(), json.writeValueAsBytes(payload));
        }
        var selected = campaign(mode);
        UUID token = tx.execute(status -> selected.claim());
        var targets = tx.execute(status -> selected.candidates(token));
        assertThat(targets).hasSize(expected ? 1 : 0);
        if (expected) {
            var target = targets.getFirst();
            assertThat(target.ruleCode()).isEqualTo("CHECKOUT_ABANDON");
            assertThat(tx.<Boolean>execute(status -> selected.emit(token, target))).isTrue();
            assertThat(tx.<Boolean>execute(status -> selected.emit(token, target))).isFalse();
            assertThat(db.queryForObject("select count(*) from ai.outbox_events", Integer.class))
                    .isEqualTo(1);
        }
    }

    CampaignStore campaign(String mode) {
        return new CampaignStoreImpl(
                campaignRows,
                identityRows,
                outboxRows,
                new com.msa.ai.global.config.campaign.CampaignProperties(mode, A + "," + B),
                json,
                clock);
    }

    @Test
    void normalDailyCapAndQuietHoursAreEnforced() {
        var normal =
                new CampaignStoreImpl(
                        campaignRows,
                        identityRows,
                        outboxRows,
                        new com.msa.ai.global.config.campaign.CampaignProperties("NORMAL", ""),
                        json,
                        clock);
        for (int i = 0; i < 3; i++) {
            UUID p =
                    product(
                            "sale" + i,
                            clock.instant().minusSeconds(3600),
                            clock.instant().minusSeconds(60));
            event(A, "add_to_wishlist", p, clock.instant().minusSeconds(120));
        }
        UUID token = store.claim();
        var targets = tx.execute(status -> normal.candidates(token));
        // 일반 모드는 SALE_OPEN을 계정마다 7일에 1건만 보내므로 관심 상품이 3개여도 1건만 나갑니다.
        assertThat(targets).hasSize(1);
        for (var target : targets) tx.executeWithoutResult(status -> normal.emit(token, target));
        assertThat(db.queryForObject("select count(*) from ai.outbox_events", Integer.class))
                .isEqualTo(1);
        assertThat(db.queryForObject("select count from ai.campaign_daily_counters", Integer.class))
                .isEqualTo(1);
        clock.now = Instant.parse("2026-11-25T12:00:00Z");
        UUID nightClaim = tx.execute(status -> normal.claim());
        assertThat(nightClaim).isNull();
    }

    @Test
    void lifecycleDeduplicatesAndConflictingBodyIsRejected() {
        UUID order = UUID.randomUUID(), product = UUID.randomUUID();
        var payload = new LinkedHashMap<String, Object>();
        payload.put(
                "eventId",
                UUID.nameUUIDFromBytes(
                        ("ORDER_LIFECYCLE:" + order + ":HELD")
                                .getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        payload.put("schemaVersion", 1);
        payload.put("type", "ORDER_LIFECYCLE");
        payload.put("phase", "HELD");
        payload.put("orderId", order);
        payload.put("buyerId", A);
        payload.put("productId", product);
        payload.put("paymentStarted", false);
        payload.put("occurredAt", clock.instant());
        byte[] body = json.writeValueAsBytes(payload);
        behavior.lifecycle(A.toString(), body);
        behavior.lifecycle(A.toString(), body);
        assertThat(db.queryForObject("select name from ai.behavior_events", String.class))
                .isEqualTo("begin_checkout");
        payload.put("quantity", 2);
        assertThatThrownBy(() -> behavior.lifecycle(A.toString(), json.writeValueAsBytes(payload)))
                .isInstanceOf(com.msa.ai.domain.behavior.exception.BehaviorException.class);
        assertThatThrownBy(() -> behavior.lifecycle(B.toString(), body))
                .isInstanceOf(com.msa.ai.domain.behavior.exception.BehaviorException.class);
        identities.withdraw(A);
        assertThat(db.queryForObject("select count(*) from ai.behavior_events", Integer.class))
                .isZero();
    }

    // 결제창 진입 후 종결 이벤트의 저장 결과와 재전송 멱등성을 검증합니다.
    @ParameterizedTest
    @CsvSource({
        "FAILED,true,checkout_abandoned",
        "EXPIRED,true,checkout_abandoned",
        "FAILED,false,checkout_abandoned",
        "EXPIRED,false,checkout_abandoned",
        "CONFIRMED,true,purchase",
        "HELD,false,begin_checkout"
    })
    void lifecycleStoresTerminalOutcomeRegardlessOfPaymentStarted(
            String phase, boolean paymentStarted, String expected) {
        UUID order = UUID.randomUUID(), product = UUID.randomUUID();
        UUID id =
                UUID.nameUUIDFromBytes(
                        ("ORDER_LIFECYCLE:" + order + ":" + phase)
                                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var payload = new LinkedHashMap<String, Object>();
        payload.put("eventId", id);
        payload.put("schemaVersion", 1);
        payload.put("type", "ORDER_LIFECYCLE");
        payload.put("phase", phase);
        payload.put("orderId", order);
        payload.put("buyerId", A);
        payload.put("productId", product);
        payload.put("paymentStarted", paymentStarted);
        payload.put("occurredAt", clock.instant());
        byte[] body = json.writeValueAsBytes(payload);
        behavior.lifecycle(A.toString(), body);
        behavior.lifecycle(A.toString(), body);
        assertThat(db.queryForList("select name from ai.behavior_events", String.class))
                .containsExactly(expected);
        assertThat(db.queryForObject("select id from ai.behavior_events", UUID.class))
                .isEqualTo(id);
        assertThat(db.queryForObject("select count from ai.behavior_daily_counters", Integer.class))
                .isEqualTo(1);
        payload.put("failureCode", "CHANGED");
        assertThatThrownBy(() -> behavior.lifecycle(A.toString(), json.writeValueAsBytes(payload)))
                .isInstanceOf(com.msa.ai.domain.behavior.exception.BehaviorException.class);
    }

    // 원본에서 발행하지 않는 중간 상태는 행동 이벤트로 저장하지 않습니다.
    @ParameterizedTest
    @CsvSource({
        "RESERVING",
        "STARTING_PAYMENT",
        "APPROVING_PAYMENT",
        "VERIFYING_PAYMENT",
        "CONFIRMING_STOCK",
        "COMPENSATING_PAYMENT",
        "RELEASING_STOCK"
    })
    void lifecycleRejectsIntermediatePhase(String phase) {
        UUID order = UUID.randomUUID();
        var payload =
                Map.of(
                        "eventId",
                        UUID.nameUUIDFromBytes(
                                ("ORDER_LIFECYCLE:" + order + ":" + phase)
                                        .getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                        "schemaVersion",
                        1,
                        "type",
                        "ORDER_LIFECYCLE",
                        "phase",
                        phase,
                        "orderId",
                        order,
                        "buyerId",
                        A,
                        "productId",
                        UUID.randomUUID(),
                        "paymentStarted",
                        true,
                        "occurredAt",
                        clock.instant());
        assertThatThrownBy(() -> behavior.lifecycle(A.toString(), json.writeValueAsBytes(payload)))
                .isInstanceOf(com.msa.ai.domain.behavior.exception.BehaviorException.class);
        assertThat(db.queryForObject("select count(*) from ai.behavior_events", Integer.class))
                .isZero();
    }

    @Test
    void invalidDemoConfigurationFailsClosed() {
        assertThat(new com.msa.ai.global.config.campaign.CampaignProperties("DEMO", "").mode())
                .isEqualTo("OFF");
        assertThat(
                        new com.msa.ai.global.config.campaign.CampaignProperties(
                                        "DEMO", "not-a-uuid")
                                .mode())
                .isEqualTo("OFF");
        assertThat(
                        new com.msa.ai.global.config.campaign.CampaignProperties(
                                        "OFF", A.toString())
                                .enabled())
                .isFalse();
    }

    @Test
    void legacyCategoryCandidateWinningAfterAudienceReadSuppressesCouponDecision() {
        UUID old =
                product(
                        "category",
                        clock.instant().minusSeconds(3600),
                        clock.instant().minusSeconds(1800));
        event(B, "view_item", old, clock.instant().minusSeconds(600));
        UUID fresh =
                product(
                        "category",
                        clock.instant().minusSeconds(300),
                        clock.instant().plusSeconds(3600));
        UUID token = store.claim();
        var target =
                store.candidates(token).stream()
                        .filter(c -> c.accountId().equals(B))
                        .findFirst()
                        .orElseThrow();
        UUID id =
                UUID.nameUUIDFromBytes(
                        ("category-candidate-v1:" + fresh + ":" + B)
                                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        db.update(
                "insert into"
                    + " ai.recommendation_candidates(id,account_id,analytics_id,product_id,created_at)"
                    + " values(?,?,?,?,?)",
                id,
                B,
                identities.get(B).analyticsId(),
                fresh,
                java.sql.Timestamp.from(clock.instant()));
        assertThat(store.emit(token, target)).isFalse();
        assertThat(
                        db.queryForObject(
                                "select count(*) from ai.campaign_daily_counters", Integer.class))
                .isZero();
        assertThat(db.queryForObject("select count(*) from ai.outbox_events", Integer.class))
                .isZero();
    }

    @Test
    void demoModeDoesNotWaitForPersistedNormalDailyCadence() {
        db.update(
                "update ai.campaign_rules set next_run_at=?",
                java.sql.Timestamp.from(clock.instant().plus(Duration.ofDays(1))));
        UUID token = store.claim();
        assertThat(token).isNotNull();
        assertThat(
                        db.queryForObject(
                                "select count(*) from ai.campaign_rules where lease_token=?",
                                Integer.class,
                                token))
                .isEqualTo(7);
        store.complete(token);
        assertThat(store.claim()).isNull();
    }
}
