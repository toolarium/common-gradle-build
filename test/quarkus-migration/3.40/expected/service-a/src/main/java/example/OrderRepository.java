/*
 * OrderRepository.java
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

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.quarkus.jackson.ObjectMapperCustomizer;
import jakarta.persistence.EntityManager;
import org.hibernate.Session;
import org.hibernate.annotations.Where;
import org.hibernate.type.SqlTypes;

public class OrderRepository {
    private static final String ORDERS = "orders";
    private static final String TOPIC = "topic";
    private static final String DELIVERED = "delivered";

    private MeterRegistry registry;
    private EntityManager entityManager;
    private Session session;

    public void store(Object order, String tenant, String topic) {
        session.save(order);
        registry.counter(ORDERS, "tenant", tenant).increment();
        registry.counter("orders", TOPIC, topic).increment();
        registry.counter(DELIVERED, TOPIC, topic).increment();
        registry.counter(DELIVERED, "topic", "other").increment();
        Counter.builder("built")
                .tag("tenant", tenant)
                .register(registry);
        registry.gauge("queue", this, repository -> 1.0);
    }

    public Object load() {
        entityManager.createNativeQuery("select created_at from orders").getResultList();
        return entityManager.createQuery("from Order o left join o.items").getSingleResult();
    }

    public int columnType() {
        return SqlTypes.JSON;
    }
}
