package com.cezar.authorizer;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class PaymentFlowTest extends IntegrationTest {

    @Test
    void openingAnAccountReturnsItAndItCanBeRead() {
        var created = shop().openAccount(100_000).expect(201);

        assertThat(created.json().propertyNames())
                .containsExactlyInAnyOrder("id", "currency", "balance", "held", "available", "createdAt");
        assertThat(created.text("currency")).isEqualTo("USD");
        assertThat(created.number("balance")).isEqualTo(100_000);
        Instant.parse(created.text("createdAt"));
        shop().expectAccount(created.id(), 100_000, 0);
    }

    @Test
    void authorizingHoldsTheMoneyForSevenDaysWithoutSpendingIt() {
        var account = shop().account(10_000);

        var authorization = shop().authorize(account, 2_500).expect(201)
                .expectMoney("AUTHORIZED", 0, 0, 0);

        assertThat(authorization.json().propertyNames()).containsExactlyInAnyOrder("id", "accountId", "reference",
                "currency", "amount", "captured", "released", "refunded", "held", "status", "declineReason",
                "expiresAt", "createdAt");
        assertThat(authorization.text("accountId")).isEqualTo(account);
        assertThat(authorization.text("reference")).isEqualTo("order-1");
        assertThat(authorization.text("currency")).isEqualTo("USD");
        assertThat(authorization.number("amount")).isEqualTo(2_500);
        assertThat(authorization.text("declineReason")).isNull();
        assertThat(Duration.between(Instant.parse(authorization.text("createdAt")),
                Instant.parse(authorization.text("expiresAt")))).isEqualTo(Duration.ofDays(7));
        shop().expectAccount(account, 10_000, 2_500);
        assertThat(shop().authorization(authorization.id()).expect(200).json()).isEqualTo(authorization.json());
    }

    @Test
    void holdingTheWholeBalanceIsApprovedAndTheNextCentIsDeclined() {
        var account = shop().account(1_000);
        shop().hold(account, 1_000);

        var declined = shop().authorize(account, 1).expect(201).expectMoney("DECLINED", 0, 0, 0);

        assertThat(declined.text("declineReason")).isEqualTo("INSUFFICIENT_FUNDS");
        assertThat(shop().authorization(declined.id()).expect(200).text("status")).isEqualTo("DECLINED");
        assertThat(db.sql("SELECT count(*) FROM ledger_entries WHERE authorization_id = ?")
                .param(UUID.fromString(declined.id())).query(Long.class).single()).isZero();
        shop().expectAccount(account, 1_000, 1_000);
    }

    @Test
    void partialCapturesSpendTheHoldUntilItIsCaptured() {
        var account = shop().account(10_000);
        var id = shop().hold(account, 3_000);

        shop().capture(id, 1_000).expect(200).expectMoney("AUTHORIZED", 1_000, 0, 0);
        shop().expectAccount(account, 9_000, 2_000);
        shop().capture(id, 500).expect(200).expectMoney("AUTHORIZED", 1_500, 0, 0);
        shop().expectAccount(account, 8_500, 1_500);
        shop().capture(id, 1_500).expect(200).expectMoney("CAPTURED", 3_000, 0, 0);
        shop().expectAccount(account, 7_000, 0);
        assertThat(ledgerEntries(id, "CAPTURE")).isEqualTo(3);

        shop().capture(id, 1).expectError(409, "authorization_closed");
        shop().voidHold(id).expectError(409, "authorization_closed");
    }

    @Test
    void voidingAnUntouchedHoldGivesEverythingBack() {
        var account = shop().account(10_000);
        var id = shop().hold(account, 3_000);

        shop().voidHold(id).expect(200).expectMoney("VOIDED", 0, 3_000, 0);

        shop().expectAccount(account, 10_000, 0);
        shop().voidHold(id).expectError(409, "authorization_closed");
        shop().capture(id, 1).expectError(409, "authorization_closed");
    }

    @Test
    void voidingAfterAPartialCaptureReleasesTheRestAndEndsAsCaptured() {
        var account = shop().account(10_000);
        var id = shop().hold(account, 3_000);
        shop().capture(id, 1_200).expect(200);

        shop().voidHold(id).expect(200).expectMoney("CAPTURED", 1_200, 1_800, 0);

        shop().expectAccount(account, 8_800, 0);
    }

    @Test
    void refundsReturnCapturedMoneyUpToTheCapturedAmountWhateverTheStatus() {
        var account = shop().account(10_000);
        var id = shop().hold(account, 3_000);
        shop().refund(id, 1).expectError(422, "amount_exceeds_captured");
        shop().capture(id, 2_000).expect(200);

        shop().refund(id, 500).expect(200).expectMoney("AUTHORIZED", 2_000, 0, 500);
        shop().expectAccount(account, 8_500, 1_000);
        shop().capture(id, 1_000).expect(200).expectMoney("CAPTURED", 3_000, 0, 500);
        shop().refund(id, 2_501).expectError(422, "amount_exceeds_captured");
        shop().refund(id, 2_500).expect(200).expectMoney("CAPTURED", 3_000, 0, 3_000);
        shop().refund(id, 1).expectError(422, "amount_exceeds_captured");

        shop().expectAccount(account, 10_000, 0);
    }

    @Test
    void capturingMoreThanIsStillHeldIsRefused() {
        var account = shop().account(10_000);
        var id = shop().hold(account, 1_000);
        shop().capture(id, 1_001).expectError(422, "amount_exceeds_held");
        shop().capture(id, 600).expect(200);

        shop().capture(id, 401).expectError(422, "amount_exceeds_held");

        shop().expectAccount(account, 9_400, 400);
    }

    @Test
    void aDeclinedAuthorizationCannotBeCapturedVoidedOrRefunded() {
        var id = shop().authorize(shop().account(0), 100).expect(201).id();

        shop().capture(id, 100).expectError(409, "authorization_closed");
        shop().voidHold(id).expectError(409, "authorization_closed");
        shop().refund(id, 100).expectError(422, "amount_exceeds_captured");
    }

    @Test
    void anotherCurrencyThanTheAccountsIsRefused() {
        var account = shop().account(1_000);

        shop().post("/v1/authorizations", Api.newKey(), Api.authorizationBody(account, 100).replace("USD", "EUR"))
                .expectError(422, "currency_mismatch");

        shop().expectAccount(account, 1_000, 0);
    }

    @Test
    void unknownAccountsAndAuthorizationsAreNotFound() {
        var unknown = UUID.randomUUID().toString();

        shop().get("/v1/accounts/" + unknown).expectError(404, "not_found");
        shop().authorization(unknown).expectError(404, "not_found");
        shop().authorize(unknown, 100).expectError(404, "not_found");
        shop().capture(unknown, 100).expectError(404, "not_found");
        shop().voidHold(unknown).expectError(404, "not_found");
        shop().refund(unknown, 100).expectError(404, "not_found");
    }

    @Test
    void anotherMerchantsAuthorizationLooksLikeItDoesNotExist() {
        var account = shop().account(10_000);
        var id = shop().hold(account, 1_000);
        shop().capture(id, 400).expect(200);
        var other = merchant("shop-b");

        other.authorization(id).expectError(404, "not_found");
        other.capture(id, 100).expectError(404, "not_found");
        other.voidHold(id).expectError(404, "not_found");
        other.refund(id, 100).expectError(404, "not_found");

        shop().authorization(id).expect(200).expectMoney("AUTHORIZED", 400, 0, 0);
        shop().expectAccount(account, 9_600, 600);
    }
}
