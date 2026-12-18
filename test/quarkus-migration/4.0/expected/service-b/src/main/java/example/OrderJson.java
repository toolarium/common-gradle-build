/*
 * OrderJson.java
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

import com.fasterxml.jackson.annotation.JsonProperty;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

public class OrderJson {
    private final ObjectMapper mapper = new ObjectMapper();

    public OrderJson() {
        mapper.registerModule(new JavaTimeModule());
    }

    public String write(Object order) {
        try {
            return mapper.writeValueAsString(order);
        } catch (JacksonException e) {
            throw new IllegalStateException(e);
        }
    }

    public JsonNode read(String json) throws JacksonException {
        return mapper.readTree(json);
    }

    public record Line(@JsonProperty("id") String id) {
    }
}
