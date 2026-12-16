/*
 * Copyright (c) 2022-2026 Cumulocity GmbH.
 *
 * SPDX-License-Identifier: Apache-2.0
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 *
 * @authors Christof Strack
 */
import * as _ from 'lodash';
import { randomIdAsString } from '../random-id';
import { API, Mapping, RepairStrategy } from '../mapping.model';
import { ContentChanges } from '../../component/json-editor/json-editor.component';
import { Content } from 'vanilla-jsoneditor';
import {
  IdentityPaths,
  PROTECTED_TOKENS
} from './processor.constants';

export interface DynamicMapperRequest {
  predecessor?: number;
  method?: string;
  api?: string;
  publishTopic?: string;
  /** Custom routing (api CUSTOM): the microservice path that is called, e.g. /service/my-processor/execute. */
  pathCumulocity?: string;
  sourceId?: string;
  externalId?: string;
  externalIdType?: string;
  request?: unknown;
  response?: unknown;
  /** Outbound: content type sent with the message, e.g. "text/plain" or "application/octet-stream"; absent for JSON. */
  contentType?: string;
  /** Outbound: the bytes of a binary payload (Base64 on the wire); `request` then shows the text it was decoded from. */
  binaryPayload?: string;
  /** Why this request failed; absent when it succeeded. */
  errorMessage?: string;
  hidden?: boolean;
}

export interface TestContext {
  mapping: Mapping;
  payload: string;
  send?: boolean;
}

export interface TestResult {
  success: boolean;
  requests: DynamicMapperRequest[];
  errors: string[];
  warnings?: string[];
  logs?: string[];
  testDeviceId?: string;
  /** true: created by this test (tagged, listed under Monitoring > Test device); false: already existed and was used as is (not tagged, not listed). */
  testDeviceCreated?: boolean;
  /** "d11r_liveTest_" + the mapping's external ID: the external ID the test device is registered under. */
  testDeviceExternalId?: string;
  /** Outbound Live Test: names of the connectors the message was published through (the saved deployment). */
  publishedConnectors?: string[];
  /**
   * Broker message key produced by the transformation (e.g. the Kafka record key). Context-level
   * rather than per-request, since one publish call reads a single key for the whole message —
   * which is why it lives here and not on DynamicMapperRequest alongside publishTopic.
   */
  key?: string;
}

export enum ProcessingType {
  UNDEFINED,
  ONE_DEVICE_MULTIPLE_VALUE,
  MULTIPLE_DEVICE_ONE_VALUE,
  MULTIPLE_DEVICE_MULTIPLE_VALUE
}

export enum SubstituteValueType {
  NUMBER,
  TEXTUAL,
  BOOLEAN,
  OBJECT,
  IGNORE,
  ARRAY
}

export interface SubstituteValue {
  value: unknown;
  type?: SubstituteValueType;
  repairStrategy: RepairStrategy;
}export function getTypedValue(subValue: SubstituteValue): unknown {
  if (subValue.type == SubstituteValueType.NUMBER) {
    return Number(subValue.value);
  } else if (subValue.type == SubstituteValueType.TEXTUAL) {
    return String(subValue.value);
  } else {
    return subValue.value;
  }
}

export const isNumeric = (num: unknown) => (typeof num === 'number' || (typeof num === 'string' && num.trim() !== '')) &&
  !isNaN(num as number);


// Re-export constants for backward compatibility
export {
  // eslint-disable-next-line @typescript-eslint/no-deprecated -- deliberate back-compat alias, see block comment above
  KEY_TIME,
  // eslint-disable-next-line @typescript-eslint/no-deprecated -- deliberate back-compat alias, see block comment above
  TOPIC_WILDCARD_MULTI,
  // eslint-disable-next-line @typescript-eslint/no-deprecated -- deliberate back-compat alias, see block comment above
  TOPIC_WILDCARD_SINGLE,
  MappingTokens,
  IdentityPaths,
  ContextDataKeys,
  ContextDataPaths,
  TopicWildcards,
  PROTECTED_TOKENS
} from './processor.constants';

export function patchC8YTemplateForTesting(template: object, mapping: Mapping) {
  const identifier = randomIdAsString();
  _.set(template, API[mapping.targetAPI].identifier, identifier);
  _.set(template, IdentityPaths.C8Y_SOURCE_ID, identifier);
}


function contentChangeAllowed(contentChanges: ContentChanges): boolean {
  // Convert both contents to JSON
  const previousJSON = contentToJSON(contentChanges.previousContent);
  const updatedJSON = contentToJSON(contentChanges.updatedContent);

  // Check if any protected token has changed
  return !hasProtectedTokenChanges(previousJSON, updatedJSON);
}

function contentToJSON(content: Content): unknown {
  if ('json' in content) {
    return content.json;
  }
  // TextContent - try to parse as JSON
  try {
    return JSON.parse(content.text);
  } catch {
    // If not valid JSON, return as-is wrapped in an object
    return { text: content.text };
  }
}

function hasProtectedTokenChanges(previous: unknown, updated: unknown): boolean {
  // Check each protected token
  for (const token of PROTECTED_TOKENS) {
    const previousValue = findTokenValue(previous, token);
    const updatedValue = findTokenValue(updated, token);

    // If token exists in either version, check if they differ
    if (previousValue !== undefined || updatedValue !== undefined) {
      if (!deepEqual(previousValue, updatedValue)) {
        return true; // Protected token has changed
      }
    }
  }
  return false;
}

function findTokenValue(obj: unknown, token: string): unknown {
  if (obj === null || obj === undefined) {
    return undefined;
  }

  if (typeof obj !== 'object') {
    return undefined;
  }

  // Check if current object has the token as a key
  if (Object.prototype.hasOwnProperty.call(obj, token)) {
    return (obj as Record<string, unknown>)[token];
  }

  // Recursively search in nested objects and arrays
  if (Array.isArray(obj)) {
    for (const item of obj) {
      const found = findTokenValue(item, token);
      if (found !== undefined) {
        return found;
      }
    }
  } else {
    for (const value of Object.values(obj as Record<string, unknown>)) {
      const found = findTokenValue(value, token);
      if (found !== undefined) {
        return found;
      }
    }
  }

  return undefined;
}

function deepEqual(a: unknown, b: unknown): boolean {
  if (a === b) return true;

  if (a === null || b === null || a === undefined || b === undefined) {
    return a === b;
  }

  if (typeof a !== typeof b) return false;

  if (typeof a !== 'object') return a === b;

  if (Array.isArray(a) && Array.isArray(b)) {
    if (a.length !== b.length) return false;
    return a.every((item, index) => deepEqual(item, b[index]));
  }

  if (Array.isArray(a) || Array.isArray(b)) return false;

  const aObj = a as Record<string, unknown>;
  const bObj = b as Record<string, unknown>;

  const aKeys = Object.keys(aObj);
  const bKeys = Object.keys(bObj);

  if (aKeys.length !== bKeys.length) return false;

  return aKeys.every(key =>
    Object.prototype.hasOwnProperty.call(bObj, key) &&
    deepEqual(aObj[key], bObj[key])
  );
}

export { contentChangeAllowed };