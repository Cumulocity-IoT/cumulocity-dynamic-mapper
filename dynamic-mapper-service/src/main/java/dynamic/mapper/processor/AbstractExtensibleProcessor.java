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

package dynamic.mapper.processor;

import java.util.Map;
import java.util.function.BiPredicate;

import dynamic.mapper.model.extension.Extension;
import dynamic.mapper.model.extension.ExtensionEntry;
import dynamic.mapper.model.Mapping;
import dynamic.mapper.processor.extension.ProcessorExtensionInbound;
import dynamic.mapper.processor.extension.ProcessorExtensionOutbound;
import dynamic.mapper.processor.runtime.ProcessingContext;
import dynamic.mapper.processor.runtime.RoutingContext;
import dynamic.mapper.core.ExtensionInboundRegistry;
import dynamic.mapper.mapping.MappingService;
import dynamic.mapper.processor.inbound.MessageDeduplicationService;
import lombok.extern.slf4j.Slf4j;

/**
 * Abstract base class for Extensible processors that provides common functionality
 * for processing using external Java extensions.
 *
 * Uses the Template Method pattern to define the overall extension processing flow
 * while allowing subclasses to customize specific steps.
 */
@Slf4j
public abstract class AbstractExtensibleProcessor<T> extends CommonProcessor {

    protected final MappingService mappingService;
    protected final ExtensionInboundRegistry extensionInboundRegistry;

    protected AbstractExtensibleProcessor(
            MappingService mappingService,
            ExtensionInboundRegistry extensionInboundRegistry) {
        this.mappingService = mappingService;
        this.extensionInboundRegistry = extensionInboundRegistry;
    }

    /**
     * The check behind {@code isDuplicate} of the extension context: same store as the Smart Function
     * {@code context.isDuplicate} and the {@code $isDuplicate} filter function. Null where nothing may be recorded
     * (a test run) or no service is wired in.
     */
    protected BiPredicate<String, Integer> duplicateCheck(
            MessageDeduplicationService deduplication, ProcessingContext<?> context,
            String tenant, boolean isolateState) {
        if (isolateState || deduplication == null) {
            return null;
        }
        String mappingIdentifier = context.getMapping().getIdentifier();
        return (fingerprint, window) -> {
            var checked = deduplication.check(tenant, mappingIdentifier, fingerprint, window);
            boolean duplicate = checked.duplicate();
            context.addDeduplicationClaim(checked.claim());
            if (duplicate) {
                context.setDroppedAsDuplicate(true);
            }
            return duplicate;
        };
    }

    /**
     * Template method that defines the overall processing flow.
     * Handles exception management and error reporting.
     */
    public void process(ProcessingContext<T> context) throws Exception {
        // Extract focused contexts
        RoutingContext routing = context.getRoutingContext();

        Mapping mapping = context.getMapping();
        String tenant = routing.getTenant();
        Boolean testing = context.isTesting();

        try {
            processWithExtension(context);
        } catch (Exception e) {
            handleProcessingError(e, context, tenant, mapping, testing);
        }
    }

    /**
     * Process using extension. Subclasses implement specific logic.
     *
     * @param context The processing context
     * @throws ProcessingException if processing fails
     */
    protected abstract void processWithExtension(ProcessingContext<T> context)
            throws ProcessingException;

    /**
     * Get extension inbound implementation for transformation.
     *
     * @param tenant The tenant identifier
     * @param extension The extension entry configuration
     * @return The extension inbound implementation, never null
     */
    protected ProcessorExtensionInbound<?> getProcessorExtensionInbound(String tenant, ExtensionEntry extension)
            throws ProcessingException {
        ExtensionEntry registeredEntry = getLoadedEntry(tenant, extension);
        ProcessorExtensionInbound<?> impl = registeredEntry.getExtensionImplInbound();
        if (impl == null) {
            throwWrongImplementation(tenant, extension, "ProcessorExtensionInbound", registeredEntry);
        }
        return impl;
    }

    /**
     * Get extension outbound implementation for transformation.
     *
     * @param tenant The tenant identifier
     * @param extension The extension entry configuration
     * @return The extension outbound implementation, never null
     */
    protected ProcessorExtensionOutbound<?> getProcessorExtensionOutbound(String tenant, ExtensionEntry extension)
            throws ProcessingException {
        ExtensionEntry registeredEntry = getLoadedEntry(tenant, extension);
        ProcessorExtensionOutbound<?> impl = registeredEntry.getExtensionImplOutbound();
        if (impl == null) {
            throwWrongImplementation(tenant, extension, "ProcessorExtensionOutbound", registeredEntry);
        }
        return impl;
    }

    /**
     * Look up the entry in the registry (not the copy stored with the mapping, which may be stale)
     * and make sure it was loaded successfully.
     */
    private ExtensionEntry getLoadedEntry(String tenant, ExtensionEntry extension) throws ProcessingException {
        Extension registeredExtension = extensionInboundRegistry.getExtension(tenant, extension.getExtensionName());
        if (registeredExtension == null) {
            throwExtensionNotFoundException(tenant, extension);
        }

        ExtensionEntry registeredEntry = registeredExtension.getExtensionEntries().get(extension.getEventName());
        if (registeredEntry == null) {
            throwExtensionEventNotFoundException(tenant, extension);
        }

        if (!Boolean.TRUE.equals(registeredEntry.getLoaded())) {
            String message = String.format("Tenant %s - Extension %s:%s is not loaded: %s", tenant,
                    extension.getExtensionName(), extension.getEventName(), registeredEntry.getMessage());
            log.warn(message);
            throw new ProcessingException(message);
        }
        return registeredEntry;
    }

    private void throwWrongImplementation(String tenant, ExtensionEntry extension, String expected,
            ExtensionEntry registeredEntry) throws ProcessingException {
        String message = String.format("Tenant %s - Extension %s:%s does not implement %s (it is %s)", tenant,
                extension.getExtensionName(), extension.getEventName(), expected, registeredEntry.getDirection());
        log.warn(message);
        throw new ProcessingException(message);
    }

    /**
     * Throw extension not found exception with formatted message.
     *
     * @param tenant The tenant identifier
     * @param extension The extension entry that was not found
     * @throws ProcessingException always
     */
    protected void throwExtensionNotFoundException(String tenant, ExtensionEntry extension)
            throws ProcessingException {
        String message = String.format("Tenant %s - Extension %s could not be found!", tenant,
                extension.getExtensionName());
        log.warn(message);
        throw new ProcessingException(message);
    }

    /**
     * Throw extension event not found exception with formatted message.
     * Used when the extension itself is registered but does not have an entry
     * for the requested event name.
     *
     * @param tenant The tenant identifier
     * @param extension The extension entry whose event could not be found
     * @throws ProcessingException always
     */
    protected void throwExtensionEventNotFoundException(String tenant, ExtensionEntry extension)
            throws ProcessingException {
        String message = String.format("Tenant %s - Extension %s does not have an entry for event %s!", tenant,
                extension.getExtensionName(),
                extension.getEventName());
        log.warn(message);
        throw new ProcessingException(message);
    }

    /**
     * Log all available extensions for debugging.
     *
     * @param tenant The tenant identifier
     * @param extensions The map of extensions
     */
    protected void logExtensions(String tenant, Map<String, Extension> extensions) {
        log.info("{} - Logging available extensions...", tenant);
        for (Map.Entry<String, Extension> entryExtension : extensions.entrySet()) {
            String extensionKey = entryExtension.getKey();
            Extension extension = entryExtension.getValue();
            log.info("{} - Extension {}: {} found contains:", tenant, extensionKey,
                    extension.getName());
            for (Map.Entry<String, ExtensionEntry> entryExtensionEntry : extension.getExtensionEntries()
                    .entrySet()) {
                String extensionEntryKey = entryExtensionEntry.getKey();
                ExtensionEntry extensionEntry = entryExtensionEntry.getValue();
                log.info("{} - ExtensionEntry {}: {} found", tenant, extensionEntryKey,
                        extensionEntry.getEventName());
            }
        }
    }

    /**
     * Handle processing errors in a subclass-specific way.
     *
     * @param e The exception that occurred
     * @param context The processing context
     * @param tenant The tenant identifier
     * @param mapping The mapping being processed
     * @param testing Whether this is a test execution
     */
    protected abstract void handleProcessingError(
            Exception e,
            ProcessingContext<T> context,
            String tenant,
            Mapping mapping,
            Boolean testing);
}
