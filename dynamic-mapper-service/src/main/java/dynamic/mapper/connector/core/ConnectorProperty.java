/*
 * Copyright (c) 2022-2026 Cumulocity GmbH.
 *
 * SPDX-License-Identifier: Apache-2.0
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *       http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 *
 *  @authors Christof Strack, Stefan Witschel
 *
 */

package dynamic.mapper.connector.core;

import java.util.LinkedHashMap;

import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.ToString;

import java.util.Map;

import jakarta.validation.constraints.NotNull;

@Data
@ToString()
@NoArgsConstructor
@AllArgsConstructor
public class ConnectorProperty implements Cloneable {

    @NotNull
	@JsonSetter(nulls = Nulls.SKIP)
	public String description;
    
    @NotNull
    @JsonSetter(nulls = Nulls.SKIP)
    public Boolean required;

    @NotNull
    @JsonSetter(nulls = Nulls.SKIP)
    public Integer order;

    @NotNull
    @JsonSetter(nulls = Nulls.SKIP)
    public ConnectorPropertyType type;

    @NotNull
    @JsonSetter(nulls = Nulls.SKIP)
    public Boolean readonly;

    @NotNull
    @JsonSetter(nulls = Nulls.SKIP)
    public Boolean hidden;

    public Object defaultValue;

    public Map<String, String> options;

    public ConnectorPropertyCondition condition;

    /** Optional display label; when absent the UI derives one from the property key. */
    public String label;

    /**
     * Optional display group (see {@link ConnectorPropertyGroup}). The UI shows the properties of a group together
     * under a legend, groups in a fixed order and properties inside a group by {@link #order}.
     */
    public String group;

    public ConnectorProperty(String description, Boolean required, Integer order, ConnectorPropertyType type,
            Boolean readonly, Boolean hidden, Object defaultValue, Map<String, String> options,
            ConnectorPropertyCondition condition) {
        this(description, required, order, type, readonly, hidden, defaultValue, options, condition, null, null);
    }

    @Override
    public ConnectorProperty clone() {
        try {
            ConnectorProperty cloned = (ConnectorProperty) super.clone();
            // Deep clone mutable collections
            if (this.options != null) {
                cloned.options = new LinkedHashMap<>(this.options);
            }
            if (this.condition != null) {
                cloned.condition = this.condition.clone();
            }
            return cloned;
        } catch (CloneNotSupportedException e) {
            throw new AssertionError("Cloning failed for ConnectorProperty", e);
        }
    }
}
