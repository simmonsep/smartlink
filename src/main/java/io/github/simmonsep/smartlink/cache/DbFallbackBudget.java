package io.github.simmonsep.smartlink.cache;

import java.util.concurrent.atomic.AtomicLong;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Per-second budget for database reads performed while Redis is unavailable.
 *
 * <p>Without a budget, a Redis outage simply moves the whole redirect load onto PostgreSQL. When the
 * budget is exhausted the endpoint answers {@code 503} so the failure is visible and bounded instead
 * of turning into a database outage.</p>
 */
@Component
public class DbFallbackBudget {

    private final int budgetPerSecond;
    private final AtomicLong currentSecond = new AtomicLong(-1);
    private final AtomicLong usedInSecond = new AtomicLong();

    public DbFallbackBudget(@Value("${app.cache.db-fallback-budget-per-second}") int budgetPerSecond) {
        this.budgetPerSecond = budgetPerSecond;
    }

    public boolean tryAcquire() {
        long second = System.currentTimeMillis() / 1000L;
        long observed = currentSecond.get();
        if (observed != second && currentSecond.compareAndSet(observed, second)) {
            usedInSecond.set(0);
        }
        return usedInSecond.incrementAndGet() <= budgetPerSecond;
    }

    public int budgetPerSecond() {
        return budgetPerSecond;
    }
}
