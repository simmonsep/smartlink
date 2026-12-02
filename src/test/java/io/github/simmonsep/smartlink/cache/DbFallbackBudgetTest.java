package io.github.simmonsep.smartlink.cache;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**
 * The database fallback budget is what keeps a Redis outage from turning into a database outage, so its
 * arithmetic deserves a deterministic test of its own - the integration test cannot pin it, because it
 * resets on the wall clock.
 */
class DbFallbackBudgetTest {

    @Test
    void grantsTheBudgetAndThenRefuses() {
        DbFallbackBudget budget = new DbFallbackBudget(2);
        assertThat(budget.tryAcquire()).isTrue();
        assertThat(budget.tryAcquire()).isTrue();
        assertThat(budget.tryAcquire())
            .as("the third read in the same second must be refused")
            .isFalse();
        assertThat(budget.tryAcquire()).isFalse();
    }

    @Test
    void aZeroBudgetNeverGrants() {
        DbFallbackBudget budget = new DbFallbackBudget(0);
        for (int i = 0; i < 5; i++) {
            assertThat(budget.tryAcquire())
                .as("with no budget the outage must be visible immediately")
                .isFalse();
        }
    }

    @Test
    void theBudgetRefillsWithTheNextSecond() throws Exception {
        DbFallbackBudget budget = new DbFallbackBudget(1);
        assertThat(budget.tryAcquire()).isTrue();
        assertThat(budget.tryAcquire()).isFalse();

        // Wait for the wall clock to move to the next second, then one more read is allowed.
        long started = System.currentTimeMillis();
        while (System.currentTimeMillis() / 1000L == started / 1000L) {
            Thread.sleep(10);
        }
        assertThat(budget.tryAcquire())
            .as("a new second restores the budget")
            .isTrue();
    }

    @Test
    void exposesTheConfiguredBudget() {
        assertThat(new DbFallbackBudget(300).budgetPerSecond()).isEqualTo(300);
    }
}
