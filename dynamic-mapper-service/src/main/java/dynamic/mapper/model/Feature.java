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

package dynamic.mapper.model;

import lombok.Getter;
import lombok.Setter;
import lombok.ToString;

import jakarta.validation.constraints.NotNull;

import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;

import io.swagger.v3.oas.annotations.media.Schema;

@Getter
@Setter
@Schema(description = "Feature flags for the dynamic mapping service")
@ToString()
public class Feature {
    @Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "Flag to check if outbound mapping is enabled or not", example = "true")
    @NotNull
    private Boolean outputMappingEnabled;

    @Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "Flag to check if external extensions are enabled or not", example = "true")
    @NotNull
    private Boolean externalExtensionsEnabled;

    @Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "Flag to check if the logged in user has the CREATE Role", example = "true")
    @NotNull
    private Boolean userHasMappingCreateRole;

    @Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "Flag to check if the logged in user has the ADMIN Role", example = "true")
    @NotNull
    private Boolean userHasMappingAdminRole;

    @Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "Flag to check if pulsar is available", example = "true")
    @NotNull
    private Boolean pulsarAvailable;

    @Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "Flag to check if the device isolation for messages on over the Cumulocity MQTT Service is enabled", example = "true")
    @NotNull
    private Boolean deviceIsolationMQTTServiceEnabled;

    @Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "Suppress deprecation warning in UI.", example = "false")
    @NotNull
    @JsonSetter(nulls = Nulls.SKIP)
    private Boolean suppressDeprecationWarning;

    @Schema(requiredMode = Schema.RequiredMode.NOT_REQUIRED, description = "Holds the version string of the last accepted SUBSTITUTION_AS_CODE deprecation notice (e.g. '6.2.0'). If the value matches the current release version the notice is not shown again.", example = "6.2")
    @JsonSetter(nulls = Nulls.SKIP)
    private String acceptedDeprecationNotice;

    @Schema(requiredMode = Schema.RequiredMode.NOT_REQUIRED, description = "Version of the deployed microservice. The UI compares it with its own version to warn about an incompatible UI package.", example = "6.6.2")
    private String backendVersion;
}
