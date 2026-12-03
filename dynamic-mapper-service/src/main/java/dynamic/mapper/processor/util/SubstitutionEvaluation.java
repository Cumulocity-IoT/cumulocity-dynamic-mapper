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

package dynamic.mapper.processor.util;



import dynamic.mapper.processor.model.SubstituteValue;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.jayway.jsonpath.DocumentContext;

import dynamic.mapper.model.Mapping;
import dynamic.mapper.model.Substitution;
import dynamic.mapper.processor.model.SubstituteValue.TYPE;
import lombok.extern.slf4j.Slf4j;

/**
 * Static utility methods for evaluating extracted substitution content and
 * building nested JSON structures. Not instantiable.
 */
@Slf4j
public final class SubstitutionEvaluation {

    private SubstitutionEvaluation() {
        // utility class
    }

    public static void addNestedValue(DocumentContext jsonObject, String path, Object value) {
        String[] parts = path.split("\\.");
        StringBuilder currentPath = new StringBuilder("$");

        // Create all parent objects/arrays except the last one
        for (int i = 0; i < parts.length - 1; i++) {
            String part = parts[i];

            if (containsArrayIndex(part)) {
                String[] arrayParts = parseArrayNotation(part);
                String arrayName = arrayParts[0];
                int index = Integer.parseInt(arrayParts[1]);

                // Create the array if it doesn't exist
                try {
                    jsonObject.read(currentPath + "." + arrayName);
                } catch (Exception e) {
                    jsonObject.put(currentPath.toString(), arrayName, new ArrayList<>());
                }

                // Ensure array has enough elements
                ensureArraySize(jsonObject, currentPath + "." + arrayName, index + 1);

                // The element becomes the object to nest into. Keep it when it already is an object (for
                // example from the target template), like the regular-property branch below; replacing it
                // would drop its other fields. Padding and missing elements are null: start an empty object.
                String elementPath = currentPath + "." + arrayName + "[" + index + "]";
                Object existingElement = null;
                try {
                    existingElement = jsonObject.read(elementPath);
                } catch (Exception e) {
                    // not readable: treated as missing
                }
                if (!(existingElement instanceof Map)) {
                    jsonObject.set(elementPath, new HashMap<>());
                }
                currentPath.append(".").append(arrayName).append("[").append(index).append("]");
            } else {
                // Regular object property
                try {
                    jsonObject.read(currentPath + "." + part);
                } catch (Exception e) {
                    jsonObject.put(currentPath.toString(), part, new HashMap<>());
                }
                currentPath.append(".").append(part);
            }
        }

        // Handle the final part (could also be an array)
        String finalPart = parts[parts.length - 1];
        if (containsArrayIndex(finalPart)) {
            String[] arrayParts = parseArrayNotation(finalPart);
            String arrayName = arrayParts[0];
            int index = Integer.parseInt(arrayParts[1]);

            // Create the array if it doesn't exist
            try {
                jsonObject.read(currentPath + "." + arrayName);
            } catch (Exception e) {
                jsonObject.put(currentPath.toString(), arrayName, new ArrayList<>());
            }

            // Ensure array has enough elements
            ensureArraySize(jsonObject, currentPath + "." + arrayName, index + 1);

            // Set the final value
            jsonObject.set(currentPath + "." + arrayName + "[" + index + "]", value);
        } else {
            // Regular final property
            jsonObject.put(currentPath.toString(), finalPart, value);
        }
    }

    private static boolean containsArrayIndex(String part) {
        return part.contains("[") && part.contains("]");
    }

    private static String[] parseArrayNotation(String part) {
        int openBracket = part.indexOf('[');
        int closeBracket = part.indexOf(']');

        String arrayName = part.substring(0, openBracket);
        String indexStr = part.substring(openBracket + 1, closeBracket);

        return new String[] { arrayName, indexStr };
    }

    private static void ensureArraySize(DocumentContext jsonObject, String arrayPath, int requiredSize) {
        try {
            List<Object> array = jsonObject.read(arrayPath);
            while (array.size() < requiredSize) {
                array.add(null);
            }
            jsonObject.set(arrayPath, array);
        } catch (Exception e) {
            // Array doesn't exist, create it with required size
            List<Object> newArray = new ArrayList<>();
            for (int i = 0; i < requiredSize; i++) {
                newArray.add(null);
            }
            jsonObject.set(arrayPath, newArray);
        }
    }

    public static void processSubstitute(String tenant,
            List<SubstituteValue> processingCacheEntry,
            Object extractedSourceContent, Substitution substitution, Mapping mapping) {
        extractedSourceContent = normalizeArray(extractedSourceContent);
        if (extractedSourceContent == null) {
            SubstitutionEvaluation.log.warn("{} - Substitution {} not in message payload. Check your mapping {}",
                    tenant,
                    substitution, mapping.getMappingTopic());
            processingCacheEntry
                    .add(new SubstituteValue(extractedSourceContent,
                            SubstituteValue.TYPE.IGNORE, substitution.getRepairStrategy(),
                            substitution.getExpandArray()));
        } else if (SubstitutionEvaluation.isTextual(extractedSourceContent)) {
            processingCacheEntry.add(
                    new SubstituteValue(extractedSourceContent,
                            TYPE.TEXTUAL, substitution.getRepairStrategy(), substitution.getExpandArray()));
        } else if (SubstitutionEvaluation.isNumber(extractedSourceContent)) {
            processingCacheEntry
                    .add(new SubstituteValue(extractedSourceContent,
                            SubstituteValue.TYPE.NUMBER, substitution.getRepairStrategy(),
                            substitution.getExpandArray()));
        } else if (SubstitutionEvaluation.isArray(extractedSourceContent)) {
            processingCacheEntry
                    .add(new SubstituteValue(extractedSourceContent,
                            SubstituteValue.TYPE.ARRAY, substitution.getRepairStrategy(),
                            substitution.getExpandArray()));
        } else if (SubstitutionEvaluation.isBoolean(extractedSourceContent)) {
            processingCacheEntry
                    .add(new SubstituteValue(extractedSourceContent,
                            SubstituteValue.TYPE.BOOLEAN, substitution.getRepairStrategy(),
                            substitution.getExpandArray()));
        } else {
            processingCacheEntry
                    .add(new SubstituteValue(extractedSourceContent,
                            SubstituteValue.TYPE.OBJECT, substitution.getRepairStrategy(),
                            substitution.getExpandArray()));
        }

    }

    /**
     * A Java array (for example a String[] from a custom deserializer or extension) is treated like a
     * JSON array: converted to a List, so it is classified as ARRAY and can be expanded. Everything else,
     * including null and collections, is returned unchanged.
     */
    public static Object normalizeArray(Object obj) {
        if (obj == null || !obj.getClass().isArray()) {
            return obj;
        }
        int length = java.lang.reflect.Array.getLength(obj);
        List<Object> list = new ArrayList<>(length);
        for (int i = 0; i < length; i++) {
            list.add(java.lang.reflect.Array.get(obj, i));
        }
        return list;
    }

    public static Boolean isTextual(Object obj) {
        return obj != null && obj instanceof String;
    }

    public static Boolean isArray(Object obj) {
        return obj != null && obj instanceof Collection;
    }

    public static Boolean isBoolean(Object obj) {
        return obj != null && obj instanceof Boolean;
    }

    public static Boolean isNumber(Object obj) {
        return obj != null && obj instanceof Number;
    }
}
