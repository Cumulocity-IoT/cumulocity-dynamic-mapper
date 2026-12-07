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

import dynamic.mapper.model.extension.ExtensionEntry;
import dynamic.mapper.model.status.MappingStatus;
import dynamic.mapper.model.validation.ValidationError;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.fasterxml.jackson.databind.annotation.JsonPOJOBuilder;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import lombok.ToString;
import jakarta.validation.constraints.NotNull;
import java.io.Serializable;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.regex.Pattern;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;

import io.swagger.v3.oas.annotations.media.Schema;

@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonDeserialize(builder = Mapping.MappingBuilder.class)
// See Substitution.java for why both Jackson 2 and Jackson 3 builder annotations
// are needed under Spring Boot 4's default Jackson 3 MVC converter.
@tools.jackson.databind.annotation.JsonDeserialize(builder = Mapping.MappingBuilder.class)
@ToString(exclude = { "sourceTemplate", "targetTemplate", "code" })
@Schema(description = "Mapping configuration for transforming data between external systems and Cumulocity IoT")
public class Mapping implements Serializable {

    public static final String TOKEN_IDENTITY = "_IDENTITY_";
    public static final String TOKEN_TOPIC_LEVEL = "_TOPIC_LEVEL_";

    // Matches "_IDENTITY_.externalId" / "_IDENTITY_.c8ySourceId" as a whole token,
    // whether it is the entire path or embedded in a larger JSONata expression,
    // e.g. "\"externalId_.\" & _IDENTITY_.externalId"
    private static final Pattern IDENTITY_EXTERNAL_ID_REFERENCE = Pattern
            .compile("(?<![\\w])" + Pattern.quote(TOKEN_IDENTITY + ".externalId") + "(?![\\w])");
    private static final Pattern IDENTITY_C8Y_SOURCE_ID_REFERENCE = Pattern
            .compile("(?<![\\w])" + Pattern.quote(TOKEN_IDENTITY + ".c8ySourceId") + "(?![\\w])");
    public static final String TOKEN_CONTEXT_DATA = "_CONTEXT_DATA_";
    public static final String CONTEXT_DATA_KEY_NAME = "key";
    /**
     * Placeholder seeded into the outbound target template's {@code _CONTEXT_DATA_.key} so the
     * field is visible/mappable in the template editor. It must never reach the broker as a real
     * message key — every outbound processor that reads the key filters it out.
     */
    public static final String CONTEXT_DATA_KEY_PLACEHOLDER = "dummy";
    public static final String CONTEXT_DATA_METHOD_NAME = "method";
    public static final String KEY_TIME = "time";

    public static final String SPLIT_TOPIC_REGEXP = "((?<=/)|(?=/))";
    /**
     * Read-only sentinel identifying the catch-all mapping status — the bucket for messages that
     * matched no mapping. It is only ever passed to
     * {@code MappingService.getMappingStatus(tenant, mapping)}, which reads its {@code identifier}
     * to look the per-tenant status up.
     *
     * <p><strong>Never mutate it, and never use it as a per-tenant carrier.</strong> It is one
     * instance shared by every subscribed tenant, so any field written here would be observed by
     * all of them — the defect that {@code MappingStatus.UNSPECIFIED_MAPPING_STATUS} had before it
     * was replaced by {@link MappingStatus#createUnspecified()} (a per-tenant factory).
     * {@code final} so it cannot be swapped out at runtime.
     */
    public static final Mapping UNSPECIFIED_MAPPING;

    static final String REGEXP_REMOVE_TRAILING_SLASHES = "#\\/$";
    static final String REGEXP_REDUCE_LEADING_TRAILING_SLASHES = "(\\/{2,}$)|(^\\/{2,})";
    static String TOPIC_WILDCARD_MULTI = "#";
    static String TOPIC_WILDCARD_SINGLE = "+";

    static {
        UNSPECIFIED_MAPPING = Mapping.builder().id(MappingStatus.IDENT_UNSPECIFIED_MAPPING)
                .identifier(MappingStatus.IDENT_UNSPECIFIED_MAPPING)
                .build();
    }

    @JsonPOJOBuilder(withPrefix = "", buildMethodName = "build")
    @tools.jackson.databind.annotation.JsonPOJOBuilder(withPrefix = "", buildMethodName = "build")
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class MappingBuilder {
        // Lombok will generate all the builder methods
    }

    @Builder.Default
    @Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "Unique identifier for the mapping generated by Cumulocity Core", example = "34573838974")
    @NotNull
    private String id = "id";

    // Not required on input: exports omit it, and createMapping generates one when it is missing.
    @Schema(requiredMode = Schema.RequiredMode.NOT_REQUIRED, description = "Generated identifier for the mapping; assigned on creation when omitted", example = "l19zjk")
    private String identifier;

    @Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "Display name for the mapping", example = "Temperature Sensor Data Mapping")
    @NotNull
    private String name;

    @Schema(description = "Topic where outbound messages will be published", example = "device/+/temperature")
    private String publishTopic;

    @Schema(description = "Sample topic for outbound publishing", example = "device/sensor001/temperature")
    private String publishTopicSample;

    @Schema(description = "Topic pattern for incoming messages (supports MQTT wildcards)", example = "sensors/+/data")
    private String mappingTopic;

    @Schema(description = "Sample topic for incoming messages", example = "sensors/temp001/data")
    private String mappingTopicSample;

    @Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "Target API for the mapping", implementation = API.class)
    @NotNull
    private API targetAPI;

    @Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "Direction of data flow", implementation = Direction.class, example = "INBOUND")
    @NotNull
    @JsonSetter(nulls = Nulls.SKIP)
    private Direction direction;

    @Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "JSON template for source data structure", example = "{\"temperature\": 25.5, \"deviceId\": \"sensor001\"}")
    @NotNull
    private String sourceTemplate;

    @Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "JSON template for target data structure", example = "{\"source\": {\"id\": \"sensor001\"}, \"type\": \"c8y_TemperatureMeasurement\"}")
    @NotNull
    private String targetTemplate;

    @Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "Type of mapping payload", implementation = MappingType.class, example = "JSON")
    @JsonSetter(nulls = Nulls.SKIP)
    private MappingType mappingType;

    @Builder.Default
    @Schema(description = "Type of processing the transformation", implementation = TransformationType.class, example = "JSONATA")
    @NotNull
    private TransformationType transformationType = TransformationType.JSONATA;

    @Builder.Default
    @Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "Array of field substitutions for data transformation")
    @NotNull
    private Substitution[] substitutions = new Substitution[0];

    @Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "Whether the mapping is currently active", example = "true")
    @NotNull
    private Boolean active;

    @Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "Whether debug mode is enabled for this mapping", example = "false")
    @NotNull
    private Boolean debug;

    /** Never null: a mapping built without the flag is not in debug mode (callers unbox this). */
    public Boolean getDebug() {
        return Boolean.TRUE.equals(debug);
    }

    @Schema(description = "Whether the mapping has been tested - DEPRECATED: This property is no longer used and will be removed in a future version", example = "true", deprecated = true)
    @Deprecated(since = "6.1.2", forRemoval = true)
    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) // Only accept on input, don't serialize on output
    private Boolean tested;

    // Add a custom setter to handle migration
    @JsonSetter("tested")
    @Deprecated
    public void setTested(Boolean tested) {
        // Log warning if value is being set
        if (tested != null) {
            // Optionally log: "tested is deprecated and will be ignored"
        }
        // Don't actually store the value, or set to null
        this.tested = null;
    }

    @Schema(description = "Whether the mapping supports message context - DEPRECATED: This property is no longer used and will be removed in a future version", example = "false", deprecated = true)
    @Deprecated(since = "6.1..2", forRemoval = true)
    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) // Only accept on input, don't serialize on output
    private Boolean supportsMessageContext;

    // Add a custom setter to handle migration
    @JsonSetter("supportsMessageContext")
    @Deprecated
    public void setSupportsMessageContext(Boolean supportsMessageContext) {
        // Log warning if value is being set
        if (supportsMessageContext != null) {
            // Optionally log: "supportsMessageContext is deprecated and will be ignored"
        }
        // Don't actually store the value, or set to null
        this.supportsMessageContext = null;
    }

    @Builder.Default
    @Schema(description = "Whether events can have attachments", example = "false")
    @JsonSetter(nulls = Nulls.SKIP)
    private Boolean eventWithAttachment = false;

    @Builder.Default
    @Schema(description = "Whether to create devices that don't exist", example = "true")
    @JsonSetter(nulls = Nulls.SKIP)
    private Boolean createNonExistingDevice = false;

    @Builder.Default
    @Schema(description = "Whether to update existing devices", example = "true")
    @JsonSetter(nulls = Nulls.SKIP)
    private Boolean updateExistingDevice = false;

    @Builder.Default
    @Schema(description = "Whether to automatically acknowledge operations", example = "false")
    @JsonSetter(nulls = Nulls.SKIP)
    private Boolean autoAckOperation = false;

    @Builder.Default
    @Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "Whether to use external ID for device identification", example = "true")
    @NotNull
    private Boolean useExternalId = false;

    @Schema(description = "Type of external ID to use", example = "c8y_Serial")
    private String externalIdType;

    @Schema(description = "Extension configuration for custom processing")
    @JsonSetter(nulls = Nulls.SKIP)
    private ExtensionEntry extension;

    @Builder.Default
    @Schema(description = "Filter expression (condition) if mapping should be applied", example = "telemetry.telemetryReadings[0].value >15")
    @JsonSetter(nulls = Nulls.SKIP)
    private String filterMapping = "true";

    @Schema(description = "Filter expression for inventory queries", example = "has(c8y_IsDevice)")
    @JsonSetter(nulls = Nulls.SKIP)
    private String filterInventory;

    @Builder.Default
    @Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "Number of consecutive failures after which the mapping is automatically deactivated. 0 (the default) disables the check. The counter is reset by the first message that processes without an error, and on (re)activation.", example = "10")
    private long maxFailureCount = 0;

    @Builder.Default
    @Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "Requested delivery guarantee. Clamped at runtime to what the connector the mapping is deployed to actually supports.", implementation = Qos.class, example = "AT_LEAST_ONCE")
    @NotNull
    @JsonSetter(nulls = Nulls.SKIP)
    private Qos qos = Qos.DEFAULT;

    @Schema(description = "Base64 encoded code for custom substitutions")
    private String code;

    @Builder.Default
    @Schema(description = "Define substitutions as JavaScript code")
    @Deprecated(since = "version-6.0", forRemoval = true)
    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) // Only accept on input, don't serialize on output
    private Boolean substitutionsAsCode = false;

    @Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "Timestamp of last update", example = "1640995200000")
    @NotNull
    private long lastUpdate;

    @Builder.Default
    @Schema(description = "Semantic version (MAJOR.MINOR.PATCH) of the currently active configuration, unique within a mapping line", example = "1.0.0")
    @JsonSetter(nulls = Nulls.SKIP)
    private String version = "1.0.0";

    @Builder.Default
    @Schema(description = "Whether the mapping line has unpublished draft changes that differ from the active version", example = "false")
    @JsonSetter(nulls = Nulls.SKIP)
    private boolean draftDirty = false;

    @Schema(description = "Free-text change note for the active version", example = "Initial version")
    private String versionNote;

    public static final String SMART_FUNCTION_NAME = "onMessage";

    /**
     * How a mapping is identified in messages meant for people: its name and, once it is persisted,
     * its id in square brackets ({@code Axioma Meter [20623140]}) — the two things the mapping
     * list shows. NOT the {@link #identifier}: that is an internal key (hidden in the UI) that
     * means nothing to the user reading the message. Not a bean property, so it is not serialized.
     */
    public String displayLabel() {
        String label = name != null && !name.isBlank() ? name : "(unnamed mapping)";
        return id != null && !id.isBlank() ? label + " [" + id + "]" : label;
    }

    /**
     * Mappings are the same when their ids are. A mapping without an id (not saved yet) equals only itself
     * instead of throwing a NullPointerException.
     *
     * <p>There is deliberately no matching {@code hashCode}: the per-tenant dirty set of the MappingService
     * holds Mapping instances, and a hash by id would make "mark this instance dirty" a no-op while an older
     * instance with the same id is in the set, so the stale one would be persisted.
     */
    @Override
    public boolean equals(Object m) {
        if (this == m) {
            return true;
        }
        return (m instanceof Mapping other) && id != null && id.equals(other.id);
    }

    @JsonIgnore
    public String getGenericDeviceIdentifier() {
        if (useExternalId && !("").equals(externalIdType)) {
            return (Mapping.TOKEN_IDENTITY + ".externalId");
        } else {
            return (Mapping.TOKEN_IDENTITY + ".c8ySourceId");
        }
    }

    @JsonIgnore
    public Boolean definesDeviceIdentifier(
            Substitution sub) {
        String path = Direction.INBOUND.equals(direction) ? sub.getPathTarget() : sub.getPathSource();
        if (path == null) {
            return false;
        }
        return IDENTITY_EXTERNAL_ID_REFERENCE.matcher(path).find()
                || IDENTITY_C8Y_SOURCE_ID_REFERENCE.matcher(path).find();
    }

    @JsonIgnore
    public void sortSubstitutions() {
        Substitution[] sortedSubstitutions = Arrays.stream(substitutions).sorted(
                (s1, s2) -> -(Boolean.valueOf(definesDeviceIdentifier(s1))
                        .compareTo(
                                Boolean.valueOf(definesDeviceIdentifier(s2)))))
                .toArray(size -> new Substitution[size]);
        substitutions = sortedSubstitutions;
    }

    /*
     * "_IDENTITY_.externalId" => source.id
     */
    @JsonIgnore
    public String transformGenericPath2C8YPath(String originalPath) {
        // "_IDENTITY_.externalId" => source.id
        if (getGenericDeviceIdentifier().equals(originalPath)) {
            return targetAPI.identifier;
        } else {
            return originalPath;
        }
    }

    /*
     * source.id => "_IDENTITY_.externalId"
     */
    @JsonIgnore
    public String transformC8YPath2GenericPath(String originalPath) {
        if (targetAPI.identifier.equals(originalPath)) {
            return getGenericDeviceIdentifier();
        } else {
            return originalPath;
        }
    }

    @JsonIgnore
    public List<String> getPathTargetForDeviceIdentifiers() {
        List<String> pss = Arrays.stream(substitutions)
                .filter(sub -> definesDeviceIdentifier(sub))
                .map(sub -> sub.getPathTarget())
                .toList();
        return pss;
    }

    public static String[] splitTopicIncludingSeparatorAsArray(String topic) {
        topic = topic.trim();
        StringBuilder result = new StringBuilder();
        boolean wasSlash = false;

        for (char c : topic.toCharArray()) {
            if (c == '/') {
                if (!wasSlash) {
                    result.append(c);
                }
                wasSlash = true;
            } else {
                result.append(c);
                wasSlash = false;
            }
        }
        return result.toString().split(SPLIT_TOPIC_REGEXP);
    }

    public static List<String> splitTopicIncludingSeparatorAsList(String topic) {
        return new ArrayList<String>(
                Arrays.asList(Mapping.splitTopicIncludingSeparatorAsArray(topic)));
    }

    // Linear scans instead of regular expressions like "/+$": those backtrack quadratically on a topic made of
    // many slashes, and topics come from outside.
    private static String stripLeadingSlashes(String s) {
        int start = 0;
        while (start < s.length() && s.charAt(start) == '/') {
            start++;
        }
        return s.substring(start);
    }

    private static String stripTrailingSlashes(String s) {
        int end = s.length();
        while (end > 0 && s.charAt(end - 1) == '/') {
            end--;
        }
        return s.substring(0, end);
    }

    /** Reduces a run of two or more leading or trailing slashes to a single one. */
    private static String reduceLeadingTrailingSlashes(String s) {
        int leading = s.length() - stripLeadingSlashes(s).length();
        if (leading >= 2) {
            s = "/" + s.substring(leading);
        }
        int trailing = s.length() - stripTrailingSlashes(s).length();
        if (trailing >= 2) {
            s = s.substring(0, s.length() - trailing) + "/";
        }
        return s;
    }

    public static String[] splitTopicExcludingSeparatorAsArray(String topic, boolean cutOffLeadingSlash) {
        String topix = topic.trim();

        if (cutOffLeadingSlash) {
            // Original behavior: remove both leading and trailing slashes
            topix = stripTrailingSlashes(stripLeadingSlashes(topix));
            return topix.split("\\/");
        } else {
            // New behavior: keep leading slash, remove only trailing slashes
            topix = stripTrailingSlashes(topix);
            if (topix.startsWith("//")) {
                topix = "/" + stripLeadingSlashes(topix);
            }

            if (topix.startsWith("/")) {
                String[] parts = topix.substring(1).split("\\/");
                String[] result = new String[parts.length + 1];
                result[0] = "/";
                System.arraycopy(parts, 0, result, 1, parts.length);
                return result;
            }

            return topix.split("\\/");
        }
    }

    public static List<String> splitTopicExcludingSeparatorAsList(String topic, boolean cutOffLeadingSlash) {
        return new ArrayList<String>(
                Arrays.asList(Mapping.splitTopicExcludingSeparatorAsArray(topic, cutOffLeadingSlash)));
    }

    static Collection<ValidationError> areJSONTemplatesValid(Mapping mapping) {
        ArrayList<ValidationError> result = new ArrayList<ValidationError>();
        try {
            new JSONTokener(mapping.sourceTemplate).nextValue();
        } catch (JSONException e) {
            result.add(ValidationError.Source_Template_Must_Be_Valid_JSON);
        }

        if (!mapping.getTransformationType().equals(TransformationType.EXTENSION_JAVA)
                ) {
            try {
                if (mapping.targetTemplate.startsWith("{"))
                    new JSONObject(mapping.targetTemplate);
                if (mapping.targetTemplate.startsWith("["))
                    new JSONArray(mapping.targetTemplate);
            } catch (JSONException e) {
                result.add(ValidationError.Target_Template_Must_Be_Valid_JSON);
            }
        }

        return result;
    }

    static public String normalizeTopic(String topic) {
        if (topic == null)
            topic = "";
        // reduce multiple leading or trailing "/" to just one "/"
        String nt = reduceLeadingTrailingSlashes(topic.trim());
        // do not use starting slashes, see as well
        // https://www.hivemq.com/blog/mqtt-essentials-part-5-mqtt-topics-best-practices/
        nt = nt.replaceAll(REGEXP_REMOVE_TRAILING_SLASHES, "#");
        return nt;
    }

    static public List<Substitution> getDeviceIdentifiers(Mapping mapping) {
        List<Substitution> mp = Arrays.stream(mapping.substitutions)
                .filter(sub -> mapping.definesDeviceIdentifier(sub))
                .toList();
        return mp;
    }

    /**
     * Mapping types and transformation types that are no longer supported: such a mapping is not
     * loaded (the loader reports it in the service events) and cannot be saved. The constants only
     * remain so that stored mappings can still be parsed and named in that report.
     */
    @SuppressWarnings({"deprecation", "removal"})
    public static boolean isRetired(Mapping mapping) {
        return mapping != null
                && (MappingType.PROTOBUF_INTERNAL.equals(mapping.getMappingType())
                        || TransformationType.SUBSTITUTION_AS_CODE.equals(mapping.getTransformationType()));
    }

    @JsonIgnore
    public Boolean isTransformationAsCode() {
        return TransformationType.SMART_FUNCTION.equals(this.transformationType);
    }

}