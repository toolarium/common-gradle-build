/*
 * OrderService.java
 *
 * Copyright by toolarium, all rights reserved.
 * 
 * This file is part of the toolarium common-gradle-build.
 * 
 * The common-gradle-build is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 * 
 * The common-gradle-build is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 * 
 * You should have received a copy of the GNU General Public License
 * along with Foobar. If not, see <http://www.gnu.org/licenses/>.
 */
package example;

import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import io.smallrye.common.annotation.Blocking;
import jakarta.enterprise.context.ApplicationScoped;
import org.eclipse.microprofile.faulttolerance.Retry;
import org.hibernate.LockOptions;
import org.hibernate.Session;
import org.hibernate.jpa.QueryHints;

@ApplicationScoped
public class OrderService {
    private final PrometheusMeterRegistry registry;
    private final Session session;

    public OrderService(PrometheusMeterRegistry registry, Session session) {
        this.registry = registry;
        this.session = session;
    }

    @Retry(maxRetries = 3)
    @Blocking
    public void load(Object order) {
        session.lock(order, LockOptions.UPGRADE);
    }

    @Blocking
    public void unguarded() {
        registry.scrape();
    }

    public String hint() {
        return QueryHints.HINT_READONLY;
    }
}
