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

package dynamic.mapper.configuration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import com.cumulocity.microservice.subscription.service.MicroserviceSubscriptionsService;
import com.cumulocity.model.option.OptionPK;
import com.cumulocity.rest.representation.tenant.OptionRepresentation;
import com.cumulocity.sdk.client.SDKException;
import com.cumulocity.sdk.client.option.TenantOptionApi;
import com.fasterxml.jackson.databind.ObjectMapper;

import dynamic.mapper.model.Direction;


/**
 * Covers the JSDoc header handling in {@link ServiceConfigurationService}
 * (previously untested): new-header creation, legacy-to-two-section
 * migration, corrupted-header cleanup, stale embedded header removal, and
 * loading the shipped classpath templates.
 */
@ExtendWith(MockitoExtension.class)
class ServiceConfigurationServiceTest {

    @Mock
    private TenantOptionApi tenantOptionApi;

    @Mock
    private MicroserviceSubscriptionsService subscriptionsService;

    private ServiceConfigurationService service;
    private CodeTemplateHeaderService headers;
    private CodeTemplateLoader loader;

    @BeforeEach
    void setUp() {
        ObjectMapper objectMapper = new ObjectMapper();
        headers = new CodeTemplateHeaderService(objectMapper);
        loader = new CodeTemplateLoader(headers);
        service = new ServiceConfigurationService(tenantOptionApi, subscriptionsService, objectMapper, loader);
    }

    private static String decode(String base64) {
        return new String(Base64.getDecoder().decode(base64), StandardCharsets.UTF_8);
    }

    private static String encode(String plain) {
        return Base64.getEncoder().encodeToString(plain.getBytes(StandardCharsets.UTF_8));
    }

    private static CodeTemplate template(String code) {
        CodeTemplate t = new CodeTemplate();
        t.id = "abc12345";
        t.name = "My Template";
        t.description = "A description";
        t.templateType = TemplateType.INBOUND_SMART_FUNCTION;
        t.code = encode(code);
        t.internal = false;
        t.readonly = false;
        t.defaultTemplate = false;
        return t;
    }

    // ── rectifyHeaderInCodeTemplate ───────────────────────────────────────

    @Test
    void rectifyHeaderInCodeTemplate_createsNewHeader_whenNoneExists() {
        CodeTemplate t = template("function onMessage(msg, context) {\n  return [];\n}\n");

        headers.rectifyHeaderInCodeTemplate(t);

        String result = decode(t.code);
        assertTrue(result.startsWith("/**\n * @name My Template"), result);
        assertTrue(result.contains("@templateType INBOUND_SMART_FUNCTION"), result);
        assertTrue(result.contains("--- metadata above is auto-generated, add your documentation below ---"), result);
        assertTrue(result.contains("function onMessage"), result);
    }

    @Test
    void rectifyHeaderInCodeTemplate_keepsTsCheckDirectiveAboveTheHeader_withoutDuplicatingIt() {
        // The shipped templates open with `// @ts-check` so that `npm run check:templates` type-
        // checks them. Rectification used to see "no JSDoc at position 0", prepend a fresh header
        // and leave the real one in place, so every template came back with two.
        String onDisk = "// @ts-check\n" +
                "/**\n" +
                " * @name Old Name\n" +
                " * @description Old description\n" +
                " * @templateType INBOUND_SMART_FUNCTION\n" +
                " * @defaultTemplate true\n" +
                " * @internal true\n" +
                " * @readonly true\n" +
                " *\n" +
                " * Sample payload\n" +
                " * { \"foo\": \"bar\" }\n" +
                " */\n\n" +
                "function onMessage(msg, context) { return []; }\n";
        CodeTemplate t = template(onDisk);
        t.name = "My Template";

        headers.rectifyHeaderInCodeTemplate(t);

        String result = decode(t.code);
        // Exactly one metadata header, not two.
        assertEquals(1, countOccurrences(result, "@templateType"), result);
        assertEquals(1, countOccurrences(result, "@name"), result);
        // The directive stays on the first line and outside the comment block: inside a JSDoc it
        // would be inert and the template type-check would silently stop running.
        assertTrue(result.startsWith("// @ts-check\n"), result);
        assertEquals(1, countOccurrences(result, "// @ts-check"), result);
        assertTrue(result.indexOf("// @ts-check") < result.indexOf("/**"), result);
        // Everything the normal migration guarantees still holds.
        assertTrue(result.contains("@name My Template"), result);
        assertFalse(result.contains("@name Old Name"), result);
        assertTrue(result.contains("Sample payload"), result);
        assertTrue(result.contains("function onMessage(msg, context) { return []; }"), result);
    }

    @Test
    void rectifyHeaderInCodeTemplate_isIdempotent_forATemplateThatOpensWithADirective() {
        String onDisk = "// @ts-check\n/**\n * @name My Template\n */\n\nfunction onMessage() {}\n";
        CodeTemplate t = template(onDisk);

        headers.rectifyHeaderInCodeTemplate(t);
        String once = decode(t.code);
        headers.rectifyHeaderInCodeTemplate(t);
        String twice = decode(t.code);

        assertEquals(once, twice, "re-saving a template must not accumulate headers");
    }

    @Test
    void rectifyHeaderInCodeTemplate_migratesLegacySingleSectionHeader_preservingFreeFormDocs() {
        String legacy = "/**\n" +
                " * @name Old Name\n" +
                " * @description Old description\n" +
                " * @templateType INBOUND_SMART_FUNCTION\n" +
                " * @defaultTemplate true\n" +
                " * @internal true\n" +
                " * @readonly true\n" +
                " *\n" +
                " * Sample payload\n" +
                " * { \"foo\": \"bar\" }\n" +
                " */\n\n" +
                "function onMessage(msg, context) { return []; }\n";
        CodeTemplate t = template(legacy);
        t.name = "My Template"; // POJO is the source of truth, differs from stale header value

        headers.rectifyHeaderInCodeTemplate(t);

        String result = decode(t.code);
        // System section is regenerated from the POJO, not the stale header value
        assertTrue(result.contains("@name My Template"), result);
        assertFalse(result.contains("@name Old Name"), result);
        // Free-form docs below the old annotations are preserved, relocated after the marker
        assertTrue(result.contains("Sample payload"), result);
        assertTrue(result.contains("{ \"foo\": \"bar\" }"), result);
        int markerIdx = result.indexOf("--- metadata above is auto-generated");
        int sampleIdx = result.indexOf("Sample payload");
        assertTrue(markerIdx != -1 && sampleIdx > markerIdx, result);
        // Code body untouched
        assertTrue(result.contains("function onMessage(msg, context) { return []; }"), result);
    }

    @Test
    void rectifyHeaderInCodeTemplate_isIdempotent_onAlreadyTwoSectionHeader() {
        CodeTemplate t = template("function onMessage(msg, context) { return []; }\n");
        headers.rectifyHeaderInCodeTemplate(t);
        String firstPass = decode(t.code);

        headers.rectifyHeaderInCodeTemplate(t);
        String secondPass = decode(t.code);

        assertEquals(firstPass, secondPass);
        // No accumulation of extra blank lines between header and code body
        assertFalse(secondPass.contains("*/\n\n\n"), secondPass);
    }

    @Test
    void rectifyHeaderInCodeTemplate_cleansUpDuplicateJSDocHeaders() {
        String corrupted = "/**\n" +
                " * @name Stale\n" +
                " */\n" +
                "/**\n" +
                " * @name Also Stale\n" +
                " * @templateType INBOUND_SMART_FUNCTION\n" +
                " */\n\n" +
                "function onMessage(msg, context) { return []; }\n";
        CodeTemplate t = template(corrupted);

        headers.rectifyHeaderInCodeTemplate(t);

        String result = decode(t.code);
        assertEquals(1, countOccurrences(result, "/**"));
        assertTrue(result.contains("@name My Template"), result);
        assertTrue(result.contains("function onMessage(msg, context) { return []; }"), result);
    }

    @Test
    void rectifyHeaderInCodeTemplate_removesStaleTemplateHeaderEmbeddedInCodeBody() {
        String withStaleBodyHeader = "/**\n" +
                " * @name My Template\n" +
                " * @templateType INBOUND_SMART_FUNCTION\n" +
                " * --- metadata above is auto-generated, add your documentation below ---\n" +
                " */\n\n" +
                "/**\n" +
                " * @templateType INBOUND_SMART_FUNCTION\n" +
                " * (leftover from a previous buggy save)\n" +
                " */\n" +
                "function onMessage(msg, context) { return []; }\n";
        CodeTemplate t = template(withStaleBodyHeader);

        headers.rectifyHeaderInCodeTemplate(t);

        String result = decode(t.code);
        assertEquals(1, countOccurrences(result, "@templateType"));
        assertTrue(result.contains("function onMessage(msg, context) { return []; }"), result);
    }

    @Test
    void rectifyHeaderInCodeTemplate_doesNotMisreadTokensInFreeFormDocsAsAnnotations() {
        // The free-form doc area (below the marker) can legitimately contain text
        // that looks like an annotation (e.g. documenting a JSON field called
        // "@internal"); extractAnnotation must not pick this up in later loads.
        String withLookalikeInFreeForm = "/**\n" +
                " * @name My Template\n" +
                " * @description A description\n" +
                " * @templateType INBOUND_SMART_FUNCTION\n" +
                " * @defaultTemplate false\n" +
                " * @internal false\n" +
                " * @readonly false\n" +
                " * --- metadata above is auto-generated, add your documentation below ---\n" +
                " * Note: payload field \"@internal\" flags system-only devices.\n" +
                " */\n\n" +
                "function onMessage(msg, context) { return []; }\n";
        CodeTemplate t = template(withLookalikeInFreeForm);

        headers.rectifyHeaderInCodeTemplate(t);

        String result = decode(t.code);
        // The free-form mention survives verbatim, below the marker where the author put it...
        assertTrue(result.contains("payload field \"@internal\" flags system-only devices"), result);
        int markerIdx = result.indexOf("--- metadata above is auto-generated");
        assertTrue(markerIdx != -1 && result.indexOf("payload field") > markerIdx, result);
        // ...and it is not promoted into the regenerated system section. @internal is no longer
        // written there at all -- it is derived from @templateType -- so the only occurrence left
        // in the whole header must be the author's prose.
        assertEquals(1, countOccurrences(result, "@internal"), result);
        assertFalse(result.contains(" * @internal "), result);
        assertFalse(result.contains("@readonly"), result);
    }

    @Test
    void rectifyHeaderInCodeTemplate_keepsAWrappedDescriptionWhole() {
        // The shipped templates wrap long descriptions over several indented lines. Parsing only
        // the first line dropped the rest of the sentence into the free-form area on the next
        // save, where it read as orphaned prose below the auto-generated marker.
        String legacy = "/**\n" +
                " * @name Forward payload to tenant microservice (inbound)\n" +
                " * @description Demonstrates custom routing: forwards the incoming device payload to a\n" +
                " *              tenant-local microservice via cumulocityType: \"custom\", in addition to\n" +
                " *              creating a standard Cumulocity measurement.\n" +
                " * @templateType INBOUND_SMART_FUNCTION\n" +
                " *\n" +
                " * Sample payload\n" +
                " */\n\n" +
                "function onMessage(msg, context) { return []; }\n";
        CodeTemplate t = template(legacy);
        t.description = headers.extractAnnotation(legacy, "@description");

        assertEquals("Demonstrates custom routing: forwards the incoming device payload to a tenant-local"
                + " microservice via cumulocityType: \"custom\", in addition to creating a standard"
                + " Cumulocity measurement.", t.description);

        headers.rectifyHeaderInCodeTemplate(t);

        String result = decode(t.code);
        int markerIdx = result.indexOf("--- metadata above is auto-generated");
        // The whole description survives in the regenerated system section above the marker...
        assertEquals(t.description, headers.extractAnnotation(result, "@description"), result);
        // ...and no part of it is left stranded below it as orphaned prose
        String belowMarker = result.substring(markerIdx);
        assertFalse(belowMarker.contains("tenant-local"), belowMarker);
        assertFalse(belowMarker.contains("Cumulocity measurement."), belowMarker);
        assertTrue(belowMarker.contains("Sample payload"), belowMarker);
    }

    @Test
    void rectifyHeaderInCodeTemplate_isIdempotent_forAWrappedDescription() {
        CodeTemplate t = template("function onMessage(msg, context) { return []; }\n");
        t.description = "Demonstrates custom routing: forwards the incoming device payload to a tenant-local"
                + " microservice via cumulocityType: \"custom\", in addition to creating a standard"
                + " Cumulocity measurement.";

        headers.rectifyHeaderInCodeTemplate(t);
        String firstPass = decode(t.code);
        // Re-reading the rendered header must yield the description it was rendered from
        assertEquals(t.description, headers.extractAnnotation(firstPass, "@description"));

        headers.rectifyHeaderInCodeTemplate(t);
        assertEquals(firstPass, decode(t.code));
    }

    @Test
    void rectifyHeaderInCodeTemplate_keepsFreeFormDocsWrittenDirectlyUnderAnAnnotation() {
        // Only *indented* lines continue an annotation, so documentation that starts at the
        // normal " * " column is never swallowed into the description.
        String legacy = "/**\n" +
                " * @description Short description\n" +
                " * Sample payload\n" +
                " * { \"foo\": \"bar\" }\n" +
                " */\n\n" +
                "function onMessage(msg, context) { return []; }\n";
        assertEquals("Short description", headers.extractAnnotation(legacy, "@description"));

        CodeTemplate t = template(legacy);
        headers.rectifyHeaderInCodeTemplate(t);

        String result = decode(t.code);
        int markerIdx = result.indexOf("--- metadata above is auto-generated");
        assertTrue(result.indexOf("Sample payload") > markerIdx, result);
    }

    @Test
    void shippedTemplates_allDeclareTheirSystemMetadata() {
        ServiceConfiguration configuration = new ServiceConfiguration();
        loader.initCodeTemplates(configuration, false);

        // Exactly one default per type: a second one would only get the type's id if the
        // classpath happened to enumerate it first.
        Map<TemplateType, Long> defaultsPerType = configuration.getCodeTemplates().values().stream()
                .filter(t -> t.defaultTemplate)
                .collect(java.util.stream.Collectors.groupingBy(t -> t.templateType,
                        java.util.stream.Collectors.counting()));
        defaultsPerType.forEach((type, count) ->
                assertEquals(1L, count, "more than one @defaultTemplate for " + type));

        for (CodeTemplate t : configuration.getCodeTemplates().values()) {
            assertNotNull(t.templateType, t.name);
            assertFalse(t.description == null || t.description.isEmpty(), "missing @description: " + t.name);
            // SHARED is the one template customers own; everything else ships framework-managed,
            // and a non-internal shipped template is re-added under a fresh id on every
            // "Reset System Templates" because the purge only drops internal ones.
            //
            // Both flags are derived from the type now, so this also pins the derivation against
            // the real classpath contents rather than against a hand-written annotation.
            boolean expected = t.templateType != TemplateType.SHARED;
            assertEquals(expected, t.internal, "wrong 'internal' for shipped template: " + t.name);
            assertEquals(expected, t.readonly, "wrong 'readonly' for shipped template: " + t.name);
            assertEquals(t.templateType.isFrameworkOwnedWhenShipped(), t.internal, t.name);
        }
    }

    @Test
    void everyTemplateTypeDecidesWhetherItIsFrameworkOwned() {
        // A new TemplateType silently inherits "framework-owned", which would make a shipped
        // template of that type undeletable and uneditable. Listing the exceptions here forces
        // the decision to be made rather than defaulted into.
        for (TemplateType type : TemplateType.values()) {
            boolean expected = type != TemplateType.SHARED;
            assertEquals(expected, type.isFrameworkOwnedWhenShipped(),
                    type + ": decide explicitly whether a shipped template of this type may be "
                            + "edited and deleted, then update this test");
        }
    }

    private static int countOccurrences(String haystack, String needle) {
        int count = 0;
        int idx = 0;
        while ((idx = haystack.indexOf(needle, idx)) != -1) {
            count++;
            idx += needle.length();
        }
        return count;
    }

    // ── initCodeTemplates / addMissingInternalTemplates (classpath templates) ──

    @Test
    void initCodeTemplates_loadsShippedClasspathTemplates() {
        ServiceConfiguration configuration = new ServiceConfiguration();

        loader.initCodeTemplates(configuration, false);

        Map<String, CodeTemplate> templates = configuration.getCodeTemplates();
        assertNotNull(templates);
        assertTrue(templates.containsKey(TemplateType.SHARED.name()));
        assertTrue(templates.containsKey(TemplateType.SYSTEM.name()));

        CodeTemplate shared = templates.get(TemplateType.SHARED.name());
        assertEquals("SHARED", shared.templateType.name());
        assertTrue(shared.defaultTemplate);
        // SHARED applies to both directions, so its derived direction stays unset.
        assertNull(shared.getDirection());

        boolean hasInboundSmartFunctionDefault = templates.values().stream()
                .anyMatch(t -> t.templateType == TemplateType.INBOUND_SMART_FUNCTION && t.defaultTemplate);
        assertTrue(hasInboundSmartFunctionDefault);
    }

    @Test
    void initCodeTemplates_withOverrideSystem_preservesSharedButDropsOtherInternalTemplates() {
        ServiceConfiguration configuration = new ServiceConfiguration();
        loader.initCodeTemplates(configuration, false);
        Map<String, CodeTemplate> initial = configuration.getCodeTemplates();

        // Simulate a user-created (non-internal) custom template that must survive a reset
        CodeTemplate custom = template("function onMessage(msg, context) { return []; }\n");
        custom.id = "custom01";
        custom.internal = false;
        initial.put(custom.id, custom);

        loader.initCodeTemplates(configuration, true);

        Map<String, CodeTemplate> afterReset = configuration.getCodeTemplates();
        assertTrue(afterReset.containsKey("custom01"), "user-created template must survive a system reset");
        assertTrue(afterReset.containsKey(TemplateType.SHARED.name()));
        assertTrue(afterReset.containsKey(TemplateType.SYSTEM.name()));
    }

    @Test
    void addMissingInternalTemplates_addsATemplateWhoseNameIsTakenByAnotherTemplateType() {
        // The inbound and the outbound default both ship as "Default template for Smart Function".
        // Matching stored templates by @name alone meant the second one was never added to a
        // tenant that already had the first.
        ServiceConfiguration configuration = new ServiceConfiguration();
        loader.initCodeTemplates(configuration, false);
        Map<String, CodeTemplate> templates = configuration.getCodeTemplates();

        long inboundDefaults = templates.values().stream()
                .filter(t -> t.templateType == TemplateType.INBOUND_SMART_FUNCTION && t.defaultTemplate)
                .count();
        long outboundDefaults = templates.values().stream()
                .filter(t -> t.templateType == TemplateType.OUTBOUND_SMART_FUNCTION && t.defaultTemplate)
                .count();
        assertEquals(1, inboundDefaults);
        assertEquals(1, outboundDefaults);

        // Simulate the upgraded tenant: only the inbound default is stored
        templates.entrySet().removeIf(e -> e.getValue().templateType != TemplateType.INBOUND_SMART_FUNCTION
                || !e.getValue().defaultTemplate);

        loader.addMissingInternalTemplates(configuration);

        assertEquals(1, configuration.getCodeTemplates().values().stream()
                .filter(t -> t.templateType == TemplateType.OUTBOUND_SMART_FUNCTION && t.defaultTemplate)
                .count(), "the outbound default must be added despite sharing the inbound's name");
    }

    @Test
    void addMissingInternalTemplates_isIdempotent_noDuplicatesOnSecondCall() {
        ServiceConfiguration configuration = new ServiceConfiguration();

        boolean firstCallAdded = loader.addMissingInternalTemplates(configuration);
        int countAfterFirst = configuration.getCodeTemplates().size();

        boolean secondCallAdded = loader.addMissingInternalTemplates(configuration);
        int countAfterSecond = configuration.getCodeTemplates().size();

        assertTrue(firstCallAdded);
        assertFalse(secondCallAdded, "re-running against an already-populated map must not add duplicates");
        assertEquals(countAfterFirst, countAfterSecond);
    }

    // -------------------------------------------------------------------------
    // refreshSystemTemplate
    // -------------------------------------------------------------------------

    private ServiceConfiguration configWith(Map<String, CodeTemplate> templates) {
        ServiceConfiguration config = new ServiceConfiguration();
        config.setCodeTemplates(templates);
        return config;
    }

    private CodeTemplate storedTemplate(TemplateType type, String code, boolean internal, boolean readonly) {
        CodeTemplate t = new CodeTemplate();
        t.id = type.name();
        t.name = type.name();
        t.templateType = type;
        t.code = encode(code);
        t.internal = internal;
        t.readonly = readonly;
        t.defaultTemplate = true;
        return t;
    }

    /**
     * The whole point: an upgraded tenant must pick up a corrected SYSTEM template without anyone
     * clicking "Restore factory templates". Before this, addMissingInternalTemplates() only added
     * templates absent by @name, so a stored copy naming a Java class that had moved package kept
     * breaking every Smart Function mapping in the tenant.
     */
    @Test
    void refreshSystemTemplateReplacesAStaleStoredCopy() {
        Map<String, CodeTemplate> templates = new java.util.HashMap<>();
        templates.put(TemplateType.SYSTEM.name(),
                storedTemplate(TemplateType.SYSTEM,
                        "const RepairStrategy = Java.type('dynamic.mapper.processor.model.RepairStrategy');",
                        true, true));
        ServiceConfiguration config = configWith(templates);

        assertTrue(loader.refreshSystemTemplate(config), "a stale template must report a change");

        String refreshed = decode(config.getCodeTemplates().get(TemplateType.SYSTEM.name()).code);
        assertTrue(refreshed.contains("Java.type('dynamic.mapper.model.RepairStrategy')"),
                "expected the packaged template's class name, got: " + refreshed);
        assertFalse(refreshed.contains("dynamic.mapper.processor.model.RepairStrategy"),
                "the stale class name must be gone");
    }

    /**
     * SHARED is @internal false / @readonly false — it is where customer code lives, and the one
     * thing this must never overwrite.
     */
    @Test
    void refreshSystemTemplateLeavesSharedCodeAlone() {
        String customerCode = "// my very important shared helper\nfunction mine() { return 42; }";
        Map<String, CodeTemplate> templates = new java.util.HashMap<>();
        templates.put(TemplateType.SYSTEM.name(),
                storedTemplate(TemplateType.SYSTEM, "stale", true, true));
        templates.put(TemplateType.SHARED.name(),
                storedTemplate(TemplateType.SHARED, customerCode, false, false));
        ServiceConfiguration config = configWith(templates);

        loader.refreshSystemTemplate(config);

        assertEquals(customerCode,
                decode(config.getCodeTemplates().get(TemplateType.SHARED.name()).code),
                "SHARED holds customer code and must survive untouched");
    }

    @Test
    void refreshSystemTemplateReportsNoChangeWhenAlreadyCurrent() {
        Map<String, CodeTemplate> templates = new java.util.HashMap<>();
        templates.put(TemplateType.SYSTEM.name(), storedTemplate(TemplateType.SYSTEM, "stale", true, true));
        ServiceConfiguration config = configWith(templates);

        assertTrue(loader.refreshSystemTemplate(config));
        // Second run has nothing to do — the caller must not persist the configuration again.
        assertFalse(loader.refreshSystemTemplate(config), "an up-to-date template must report no change");
    }

    @Test
    void refreshSystemTemplateInstallsTheTemplateWhenNoneIsStored() {
        ServiceConfiguration config = configWith(new java.util.HashMap<>());

        assertTrue(loader.refreshSystemTemplate(config));
        assertNotNull(config.getCodeTemplates().get(TemplateType.SYSTEM.name()));
    }

    @Test
    void refreshSystemTemplateToleratesAConfigurationWithoutTemplates() {
        ServiceConfiguration config = configWith(null);

        assertFalse(loader.refreshSystemTemplate(config));
    }

    @Test
    void refreshSystemTemplateDoesNotTouchOtherInternalTemplates() {
        // The per-transformation sample templates are starting points users copy from; only the
        // SYSTEM preamble is refreshed here.
        Map<String, CodeTemplate> templates = new java.util.HashMap<>();
        templates.put(TemplateType.SYSTEM.name(), storedTemplate(TemplateType.SYSTEM, "stale", true, true));
        templates.put(TemplateType.INBOUND_SMART_FUNCTION.name(),
                storedTemplate(TemplateType.INBOUND_SMART_FUNCTION, "sample inbound", true, true));
        ServiceConfiguration config = configWith(templates);

        loader.refreshSystemTemplate(config);

        assertEquals("sample inbound",
                decode(config.getCodeTemplates().get(TemplateType.INBOUND_SMART_FUNCTION.name()).code));
    }

    // ── direction is derived from templateType ───────────────────────────

    @Test
    void directionIsDerivedFromTemplateTypeForEveryShippedTemplate() {
        ServiceConfiguration configuration = new ServiceConfiguration();
        loader.initCodeTemplates(configuration, false);

        for (CodeTemplate t : configuration.getCodeTemplates().values()) {
            assertEquals(t.templateType.getDirection(), t.getDirection(),
                    "direction of " + t.name + " must follow its templateType");
        }
    }

    @Test
    void aDeclaredDirectionInTheHeaderIsIgnoredAndStripped() {
        // Three shipped templates used to carry "@direction"; it is no longer parsed, and the
        // rectified header must not carry it forward either.
        CodeTemplate t = template("function onMessage(msg, context) {\n  return [];\n}\n");
        t.code = encode("/**\n * @name My Template\n * @templateType INBOUND_SMART_FUNCTION\n"
                + " * @direction OUTBOUND\n */\nfunction onMessage(msg, context) {\n  return [];\n}\n");

        headers.rectifyHeaderInCodeTemplate(t);

        assertFalse(decode(t.code).contains("@direction"), "@direction must be stripped on rectify");
        assertEquals(Direction.INBOUND, t.getDirection(), "direction follows templateType, not the header");
    }

    @Test
    void directionCannotBeSetThroughTheApi() throws Exception {
        // A PUT carrying a direction that contradicts templateType must not be able to store it.
        String json = "{\"id\":\"abc12345\",\"name\":\"My Template\",\"description\":\"d\","
                + "\"templateType\":\"INBOUND_SMART_FUNCTION\",\"direction\":\"OUTBOUND\","
                + "\"code\":\"\",\"internal\":false,\"readonly\":false,\"defaultTemplate\":false}";

        CodeTemplate parsed = new ObjectMapper().readValue(json, CodeTemplate.class);

        assertEquals(Direction.INBOUND, parsed.getDirection());
    }

    @Test
    void directionIsStillSerialized() throws Exception {
        CodeTemplate t = template("function onMessage(msg, context) {\n  return [];\n}\n");

        String json = new ObjectMapper().writeValueAsString(t);

        assertTrue(json.contains("\"direction\":\"INBOUND\""), "clients still read direction: " + json);
    }


    // ── adoptHeaderMetadataEdits ──────────────────────────────────────────

    /** A stored template whose header was generated from its fields, as after any save. */
    private CodeTemplate storedTemplate() {
        CodeTemplate t = template("function onMessage(msg, context) { return []; }\n");
        headers.rectifyHeaderInCodeTemplate(t);
        return t;
    }

    /** The stored template as the editor would send it back, with its code header hand-edited. */
    private CodeTemplate editedInEditor(CodeTemplate stored, String from, String to) {
        CodeTemplate t = template(decode(stored.code).replace(from, to));
        t.name = stored.name;
        t.description = stored.description;
        return t;
    }

    @Test
    void adoptHeaderMetadataEdits_takesANameEditedInTheHeader() {
        CodeTemplate stored = storedTemplate();
        CodeTemplate incoming = editedInEditor(stored, "@name My Template", "@name Renamed In Header");

        headers.adoptHeaderMetadataEdits(incoming, stored);
        headers.rectifyHeaderInCodeTemplate(incoming);

        assertEquals("Renamed In Header", incoming.name);
        assertEquals("Renamed In Header", headers.extractAnnotation(decode(incoming.code), "@name"));
    }

    @Test
    void adoptHeaderMetadataEdits_takesADescriptionEditedInTheHeader() {
        CodeTemplate stored = storedTemplate();
        CodeTemplate incoming = editedInEditor(stored, "@description A description", "@description New text");

        headers.adoptHeaderMetadataEdits(incoming, stored);

        assertEquals("New text", incoming.description);
        assertEquals("My Template", incoming.name);
    }

    @Test
    void adoptHeaderMetadataEdits_lets_aFormRenameWinOverTheEditorsStaleHeader() {
        CodeTemplate stored = storedTemplate();
        CodeTemplate incoming = template(stored.code == null ? "" : decode(stored.code));
        incoming.name = "Renamed By Form";
        incoming.description = "Described by form";

        headers.adoptHeaderMetadataEdits(incoming, stored);
        headers.rectifyHeaderInCodeTemplate(incoming);

        assertEquals("Renamed By Form", incoming.name);
        assertEquals("Described by form", incoming.description);
        assertEquals("Renamed By Form", headers.extractAnnotation(decode(incoming.code), "@name"));
    }

    @Test
    void adoptHeaderMetadataEdits_ignoresABlankedName() {
        CodeTemplate stored = storedTemplate();
        CodeTemplate incoming = editedInEditor(stored, "@name My Template", "@name");

        headers.adoptHeaderMetadataEdits(incoming, stored);

        assertEquals("My Template", incoming.name);
    }

    @Test
    void adoptHeaderMetadataEdits_ignoresAnnotationsInFreeFormDocsBelowTheMarker() {
        CodeTemplate stored = storedTemplate();
        String code = decode(stored.code).replace(" */\n", " * @name Not The Name\n */\n");
        CodeTemplate incoming = template(code);

        headers.adoptHeaderMetadataEdits(incoming, stored);

        assertEquals("My Template", incoming.name);
    }

    @Test
    void rectifyHeader_tellsAuthorsThatNameAndDescriptionAreEditable() {
        assertTrue(decode(storedTemplate().code).contains("can be edited here"));
    }


    // ── @samplePayload / @sampleTopic ─────────────────────────────────────

    @Test
    void extractSamplePayload_readsAMultiLineValueAsPrettyPrintedJson() {
        String header = "/**\n * @name X\n * @samplePayload\n *   {\n *     \"a\": 1,\n *     \"b\": [1, 2]\n *   }\n *\n * docs\n */";

        String sample = headers.extractSamplePayload(header);

        assertNotNull(sample);
        assertEquals("{\"a\":1,\"b\":[1,2]}", sample.replaceAll("\\s", ""));
    }

    @Test
    void extractSamplePayload_dropsAValueThatIsNotJson_andReturnsNullWhenAbsent() {
        assertNull(headers.extractSamplePayload("/**\n * @samplePayload\n *   {not json\n */"));
        assertNull(headers.extractSamplePayload("/**\n * @name X\n */"));
    }

    @Test
    void shippedSmartFunctionTemplates_allDeclareASample_andTheDefaultsDeclareBoth() {
        ServiceConfiguration configuration = new ServiceConfiguration();
        loader.initCodeTemplates(configuration, false);

        for (CodeTemplate t : configuration.getCodeTemplates().values()) {
            if (t.templateType != TemplateType.INBOUND_SMART_FUNCTION
                    && t.templateType != TemplateType.OUTBOUND_SMART_FUNCTION) {
                continue;
            }
            assertTrue(t.samplePayload != null || t.sampleTopic != null,
                    "template '" + t.name + "' declares neither @samplePayload nor @sampleTopic");
            if (t.defaultTemplate) {
                assertNotNull(t.samplePayload, "default template '" + t.name + "' needs a sample payload");
                assertNotNull(t.sampleTopic, "default template '" + t.name + "' needs a sample topic");
            }
        }
    }

    @Test
    void shippedInboundDefault_sampleMatchesTheFieldsItsCodeReads() {
        ServiceConfiguration configuration = new ServiceConfiguration();
        loader.initCodeTemplates(configuration, false);
        CodeTemplate inboundDefault = configuration.getCodeTemplates().get(TemplateType.INBOUND_SMART_FUNCTION.name());

        // The default template reads payload["sensorData"]["temp_val"]; a generic sample once
        // made its first dry run fail with a TypeError.
        assertTrue(decode(inboundDefault.code).contains("sensorData"));
        assertTrue(inboundDefault.samplePayload.contains("\"sensorData\""), inboundDefault.samplePayload);
        assertTrue(inboundDefault.samplePayload.contains("\"temp_val\""), inboundDefault.samplePayload);
        assertEquals("testSmartInbound/sensor-berlin-01", inboundDefault.sampleTopic);
    }

    @Test
    void shippedTemplates_keepTheirSampleInTheHeaderAfterBeingLoaded_andStayStableOnResave() {
        ServiceConfiguration configuration = new ServiceConfiguration();
        loader.initCodeTemplates(configuration, false);
        CodeTemplate inboundDefault = configuration.getCodeTemplates().get(TemplateType.INBOUND_SMART_FUNCTION.name());

        String loaded = decode(inboundDefault.code);
        headers.rectifyHeaderInCodeTemplate(inboundDefault);
        String resaved = decode(inboundDefault.code);

        assertTrue(loaded.contains("temp_val"), "the sample must survive header rectification");
        assertEquals(loaded, resaved, "re-saving a loaded template must not change it");
    }

    @Test
    void addMissingInternalTemplates_fillsInSamplesOfStoredTemplates_withoutOverwritingExistingOnes() {
        ServiceConfiguration fresh = new ServiceConfiguration();
        loader.initCodeTemplates(fresh, false);
        CodeTemplate packaged = fresh.getCodeTemplates().get(TemplateType.INBOUND_SMART_FUNCTION.name());

        // A tenant upgraded from a version that did not know the sample fields
        ServiceConfiguration upgraded = new ServiceConfiguration();
        loader.initCodeTemplates(upgraded, false);
        CodeTemplate stored = upgraded.getCodeTemplates().get(TemplateType.INBOUND_SMART_FUNCTION.name());
        stored.samplePayload = null;
        stored.sampleTopic = null;

        assertTrue(loader.addMissingInternalTemplates(upgraded), "a refreshed template must be reported for persisting");
        assertEquals(packaged.samplePayload, stored.samplePayload);
        assertEquals(packaged.sampleTopic, stored.sampleTopic);

        // A sample the tenant already has (or edited) is never overwritten
        stored.samplePayload = "{\"mine\":true}";
        assertFalse(loader.addMissingInternalTemplates(upgraded));
        assertEquals("{\"mine\":true}", stored.samplePayload);
    }

    // ── getServiceConfiguration must never overwrite a stored configuration ──

    @SuppressWarnings("unchecked")
    private void callForTenantRunsTheCallable() {
        when(subscriptionsService.callForTenant(any(String.class), any(java.util.concurrent.Callable.class)))
                .thenAnswer(inv -> ((java.util.concurrent.Callable<?>) inv.getArgument(1)).call());
    }

    @Test
    void getServiceConfiguration_keepsTheStoredOption_whenThePlatformFailsTransiently() {
        callForTenantRunsTheCallable();
        when(tenantOptionApi.getOption(any(OptionPK.class))).thenThrow(new SDKException(503, "unavailable"));

        assertThrows(IllegalStateException.class, () -> service.getServiceConfiguration("t1"));

        verify(tenantOptionApi, never()).save(any(OptionRepresentation.class));
    }

    @Test
    void getServiceConfiguration_keepsTheStoredOption_whenItCannotBeParsed() {
        callForTenantRunsTheCallable();
        OptionRepresentation stored = new OptionRepresentation();
        stored.setValue("{\"inventoryCacheSize\": \"not-a-number\"}");
        when(tenantOptionApi.getOption(any(OptionPK.class))).thenReturn(stored);

        assertThrows(IllegalStateException.class, () -> service.getServiceConfiguration("t1"));

        verify(tenantOptionApi, never()).save(any(OptionRepresentation.class));
    }

    @Test
    void getServiceConfiguration_initializesDefaults_onlyWhenTheOptionDoesNotExist() {
        callForTenantRunsTheCallable();
        when(tenantOptionApi.getOption(any(OptionPK.class))).thenThrow(new SDKException(404, "not found"));

        ServiceConfiguration config = service.getServiceConfiguration("t1");

        assertNotNull(config);
        verify(tenantOptionApi).save(any(OptionRepresentation.class));
    }

}
