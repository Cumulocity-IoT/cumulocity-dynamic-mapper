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
import { API, Direction, Mapping, MappingType } from './mapping.model';
import type { CodeTemplate } from '../configuration/configuration.model';

// ─── String / template utilities ─────────────────────────────────────────────

/**
 * Marks the end of the auto-generated system section of a CodeTemplate's JSDoc
 * header (@name, @description, @templateType, @direction, @defaultTemplate,
 * @internal, @readonly). Must match
 * `ServiceConfigurationService.SYSTEM_SECTION_MARKER` on the backend, which
 * generates and rewrites this section on every template save
 * (`rectifyHeaderInCodeTemplate`) — keep the two in sync.
 */
const TEMPLATE_SYSTEM_SECTION_MARKER =
  '--- metadata above is auto-generated, add your documentation below ---';

/**
 * Removes the auto-generated system-metadata section of a template's JSDoc
 * header from a code string, so template-only concepts (@name, @templateType,
 * @direction, ...) aren't carried over when the template is used as the basis
 * for a mapping's code. Any free-form documentation the template author wrote
 * below the marker (e.g. a sample payload) is preserved.
 *
 * Templates fetched from the backend always contain the marker (it's written
 * on every create/update), but this falls back to stripping the individual
 * system tags for any pre-migration data that doesn't have it yet.
 */
export function stripTemplateMetadataTags(code: string): string {
  if (!code) return code;

  const markerIndex = code.indexOf(TEMPLATE_SYSTEM_SECTION_MARKER);
  if (markerIndex !== -1) {
    const blockStart = code.lastIndexOf('/**', markerIndex);
    const markerLineEnd = code.indexOf('\n', markerIndex);
    // The marker sits inside the JSDoc block, so the next `*/` closes that same block.
    const blockEnd = code.indexOf('*/', markerIndex);
    if (blockStart !== -1 && markerLineEnd !== -1 && blockEnd !== -1) {
      const before = code.slice(0, blockStart);
      const after = code.slice(blockEnd + 2);
      // Drop leading empty continuation lines left behind by the removed system section.
      const documentation = code
        .slice(markerLineEnd + 1, blockEnd)
        .replace(/^(?:[ \t]*\*[ \t]*\n)+/, '');

      // The system section owns the block's `/**` opener. Simply cutting up to the marker line
      // would delete that opener and leave the author's documentation as a dangling `* ... */`,
      // which is a syntax error — so re-open the block whenever there is documentation to keep,
      // and remove the block entirely when there is not.
      const hasDocumentation = documentation.replace(/^[ \t]*\*?/gm, '').trim() !== '';
      const rebuilt = hasDocumentation
        ? `${before}/**\n${documentation}*/${after}`
        : before + after;
      return rebuilt.replace(/^\n+/, '');
    }
  }

  // Legacy fallback: no marker present, strip the tags most likely to conflict.
  return code.replace(/^\s*\*\s*@(?:name|description|templateType|direction|defaultTemplate|internal|readonly)\b[^\n]*\n?/gm, '');
}

/** Matches `export { a, b as c }` (optionally followed by `from '...'`) together with its trailing `;` and line break. */
const EXPORT_LIST = () => /\bexport\s*\{([^}]*)\}(\s*from\b)?[ \t]*;?[ \t]*(?:\r?\n)?/g;

/** The name a specifier such as `a`, `a as b` or `a as default` makes visible to importers. */
function exportedNameOf(specifier: string): string {
  const parts = specifier.trim().split(/\s+as\s+/);
  return parts[parts.length - 1].trim();
}

function escapeRegExp(name: string): string {
  return name.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
}

function directExportPattern(exportName: string): RegExp {
  // `export default function onMessage` exposes the name `default`, not `onMessage`, so it is not matched.
  return new RegExp(`\\bexport\\s+(?:async\\s+function|function|const|let|var|class)\\s+${escapeRegExp(exportName)}\\b`, 'g');
}

/** Number of export statements that make `exportName` visible: direct declarations plus list specifiers. */
function countExportsOf(code: string, exportName: string): { direct: number; listed: number } {
  const direct = code.match(directExportPattern(exportName))?.length ?? 0;
  let listed = 0;
  for (const m of code.matchAll(EXPORT_LIST())) {
    listed += m[1].split(',').filter(s => s.trim() && exportedNameOf(s) === exportName).length;
  }
  return { direct, listed };
}

/**
 * Returns true when `code` already exposes `exportName` as an ESM export, either as a direct export
 * (`export function onMessage(...)`) or through an export list (`export { onMessage }`,
 * `export { run as onMessage }`). Aliases to other names and default exports do not count, because the runtime
 * looks the function up by its exported name.
 * Shared by the stepper and the unified editor's code-template insertion.
 */
export function hasEsmExport(code: string, exportName: string): boolean {
  const { direct, listed } = countExportsOf(code, exportName);
  return direct + listed > 0;
}

/**
 * Returns `code` with `exportName` exported exactly once. An export that is already there in any spelling
 * (`export {onMessage};`, `export function onMessage`, `export { run as onMessage }`) is kept, so a differently
 * spelled one is not followed by a second, which the runtime rejects. Redundant exports (an AI agent that keeps
 * the old line and adds its own) are removed without dropping sibling specifiers: a direct declaration wins,
 * otherwise the last listed specifier is kept.
 */
export function ensureEsmExport(code: string, exportName: string): string {
  const { direct, listed } = countExportsOf(code, exportName);
  if (direct + listed === 0) {
    return code.trimEnd() +
      '\n\n// ── ESM export (added automatically because Support ESM is enabled) ──────────\n' +
      `export { ${exportName} };\n`;
  }
  if (direct + listed === 1 || listed === 0) return code;

  // Specifiers to keep: none when a direct declaration already exports the name, else only the last one.
  let toRemove = direct > 0 ? listed : listed - 1;
  return code.replace(EXPORT_LIST(), (match, inner: string) => {
    const specifiers = inner.split(',').filter(s => s.trim());
    const kept = specifiers.filter(s => {
      if (toRemove > 0 && exportedNameOf(s) === exportName) {
        toRemove--;
        return false;
      }
      return true;
    });
    if (kept.length === specifiers.length) return match;
    return kept.length === 0 ? '' : match.replace(`{${inner}}`, `{ ${kept.map(s => s.trim()).join(', ')} }`);
  });
}

/**
 * Seeds a new mapping's sample message from the code template it was created from.
 *
 * A code template declares the message it is written for (`samplePayload`, `sampleTopic`). Without
 * this the stepper substitutes a generic per-target sample for the empty source, and the first
 * dry run of the template's own code fails on fields that sample does not have.
 *
 * The sample is the source template (the broker message for INBOUND, the Cumulocity message for
 * OUTBOUND) and the matching topic sample. Only JSON mappings take it: the sample is a JSON
 * document, and other mapping types (raw bytes, flat file, ...) shape their source differently.
 * Fields the template does not declare are left untouched.
 */
export function applyCodeTemplateSample(
  mapping: Mapping,
  codeTemplate: CodeTemplate | undefined,
  mappingType: MappingType,
  direction: Direction
): void {
  if (!codeTemplate) {
    return;
  }
  const { samplePayload, sampleTopic, publishTopic, mappingTopic, filterMapping, targetAPI } = codeTemplate;

  // What the template reads or writes does not depend on how the payload is encoded, so these apply to
  // every mapping type. An unknown API name is ignored rather than written into the mapping.
  if (targetAPI && Object.values(API).some(api => api.name === targetAPI)) {
    mapping.targetAPI = targetAPI;
  }
  if (mappingTopic && direction === Direction.INBOUND) {
    mapping.mappingTopic = mappingTopic;
  }
  if (filterMapping && direction === Direction.OUTBOUND) {
    mapping.filterMapping = filterMapping;
  }
  if (publishTopic && direction === Direction.OUTBOUND) {
    mapping.publishTopic = publishTopic;
  }

  // OUTBOUND ANY_PAYLOAD also takes a JSON sample: its source is the Cumulocity message (JSON);
  // only the published payload is raw. INBOUND ANY_PAYLOAD sources are raw bytes, so it is excluded.
  const takesJsonSample =
    mappingType === MappingType.JSON ||
    (mappingType === MappingType.ANY_PAYLOAD && direction === Direction.OUTBOUND);
  if (!takesJsonSample) {
    return;
  }
  if (samplePayload) {
    mapping.sourceTemplate = samplePayload;
  }
  if (sampleTopic) {
    if (direction === Direction.INBOUND) {
      mapping.mappingTopicSample = sampleTopic;
    } else {
      mapping.publishTopicSample = sampleTopic;
    }
  }
}
