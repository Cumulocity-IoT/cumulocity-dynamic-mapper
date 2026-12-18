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

import { FormControl, FormGroup } from '@angular/forms';
import {
  applyCodeTemplateSample,
  ensureEsmExport,
  hasEsmExport,
  deriveSampleTopicFromTopic,
  isWildcardTopic,
  normalizeTopic,
  splitTopicExcludingSeparator,
  splitTopicIncludingSeparator,
  checkTopicsInboundAreValid,
  checkTopicsOutboundAreValid,
  topicsHaveSameStructure,
  stripTemplateMetadataTags,
  translateValidationErrorCode,
  buildBackendErrorMessage,
  configurationToYaml,
  yamlToConfiguration,
  buildTestMapping,
  isConnectorSelectionEmpty,
  tryGetLiveEditorContent,
  updateTemplatesInEditors,
  captureMappingContentSnapshot,
  hasMappingContentChanged,
  describeMappingContentChanges,
  TemplateEditorRef
} from './util';
import { CodeTemplate, Direction, Mapping, MappingType, RepairStrategy, TransformationType } from '../../shared';
import { MappingValidationError, toBackendError } from './mapping-validation-error';

// ---------------------------------------------------------------------------
// Helpers
// ---------------------------------------------------------------------------

function makeMapping(overrides: Partial<Mapping> = {}): Mapping {
  return {
    id: 'test-id',
    identifier: 'test-identifier',
    name: 'Test',
    direction: Direction.INBOUND,
    targetAPI: 'MEASUREMENT',
    mappingType: MappingType.JSON,
    transformationType: TransformationType.DEFAULT,
    substitutions: [],
    sourceTemplate: '{}',
    targetTemplate: '{}',
    mappingTopic: 'test/topic',
    mappingTopicSample: 'test/topic/sample',
    active: true,
    debug: false,
    tested: false,
    filterMapping: '',
    createNonExistingDevice: false,
    updateExistingDevice: false,
    useExternalId: false,
    externalIdType: '',
    qos: undefined,
    ...overrides
  } as Mapping;
}

// ---------------------------------------------------------------------------
// splitTopicExcludingSeparator
// ---------------------------------------------------------------------------

describe('splitTopicExcludingSeparator', () => {
  it('should return undefined for undefined input', () => {
    expect(splitTopicExcludingSeparator(undefined, false)).toBeUndefined();
  });

  it('should split a simple topic without leading slash', () => {
    expect(splitTopicExcludingSeparator('a/b/c', false)).toEqual(['a', 'b', 'c']);
  });

  it('should keep leading slash as first segment when cutOffLeadingSlash is false', () => {
    expect(splitTopicExcludingSeparator('/a/b', false)).toEqual(['/', 'a', 'b']);
  });

  it('should remove leading slash when cutOffLeadingSlash is true', () => {
    expect(splitTopicExcludingSeparator('/a/b', true)).toEqual(['a', 'b']);
  });

  it('should remove trailing slash', () => {
    expect(splitTopicExcludingSeparator('a/b/', false)).toEqual(['a', 'b']);
  });

  it('should handle single-segment topic', () => {
    expect(splitTopicExcludingSeparator('single', false)).toEqual(['single']);
  });

  it('should handle wildcards in topics', () => {
    expect(splitTopicExcludingSeparator('a/+/c', false)).toEqual(['a', '+', 'c']);
    expect(splitTopicExcludingSeparator('a/#', false)).toEqual(['a', '#']);
  });

  it('should trim leading/trailing whitespace', () => {
    expect(splitTopicExcludingSeparator('  a/b  ', false)).toEqual(['a', 'b']);
  });
});

// ---------------------------------------------------------------------------
// splitTopicIncludingSeparator
// ---------------------------------------------------------------------------

describe('splitTopicIncludingSeparator', () => {
  it('should split keeping separators as tokens', () => {
    const result = splitTopicIncludingSeparator('a/b/c');
    expect(result).toEqual(['a', '/', 'b', '/', 'c']);
  });

  it('should handle single segment', () => {
    const result = splitTopicIncludingSeparator('single');
    expect(result).toEqual(['single']);
  });
});

// ---------------------------------------------------------------------------
// normalizeTopic
// ---------------------------------------------------------------------------

describe('normalizeTopic', () => {
  it('should return empty string for undefined input', () => {
    expect(normalizeTopic(undefined)).toBe('');
  });

  it('should trim leading/trailing whitespace', () => {
    expect(normalizeTopic('  a/b  ')).toBe('a/b');
  });

  it('should reduce multiple leading slashes to one', () => {
    expect(normalizeTopic('//a/b')).toBe('/a/b');
  });

  it('should reduce multiple trailing slashes to one', () => {
    expect(normalizeTopic('a/b//')).toBe('a/b/');
  });

  it('should remove trailing slash after #', () => {
    expect(normalizeTopic('a/b/#/')).toBe('a/b/#');
  });

  it('should leave a normal topic unchanged', () => {
    expect(normalizeTopic('a/b/c')).toBe('a/b/c');
  });
});

// ---------------------------------------------------------------------------
// deriveSampleTopicFromTopic
// ---------------------------------------------------------------------------

describe('deriveSampleTopicFromTopic', () => {
  it('should return empty string for undefined input', () => {
    expect(deriveSampleTopicFromTopic(undefined)).toBe('');
  });

  it('should replace trailing # with +', () => {
    expect(deriveSampleTopicFromTopic('a/b/#')).toBe('a/b/+');
  });

  it('should leave topic without # unchanged', () => {
    expect(deriveSampleTopicFromTopic('a/b/c')).toBe('a/b/c');
  });

  it('should replace multiple trailing # signs with +', () => {
    expect(deriveSampleTopicFromTopic('a/b/###')).toBe('a/b/+');
  });
});

// ---------------------------------------------------------------------------
// isWildcardTopic
// ---------------------------------------------------------------------------

describe('isWildcardTopic', () => {
  it('should return true for topic with # wildcard', () => {
    expect(isWildcardTopic('a/b/#')).toBe(true);
  });

  it('should return true for topic with + wildcard', () => {
    expect(isWildcardTopic('a/+/c')).toBe(true);
  });

  it('should return false for topic without wildcards', () => {
    expect(isWildcardTopic('a/b/c')).toBe(false);
  });

  it('should return false for empty string', () => {
    expect(isWildcardTopic('')).toBe(false);
  });
});

// ---------------------------------------------------------------------------
// checkTopicsInboundAreValid (form validator)
// ---------------------------------------------------------------------------

describe('checkTopicsInboundAreValid', () => {
  function makeControl(mappingTopic: string, mappingTopicSample: string): FormGroup {
    return new FormGroup({
      mappingTopic: new FormControl(mappingTopic),
      mappingTopicSample: new FormControl(mappingTopicSample)
    });
  }

  it('should return null and mark mappingTopic invalid when mappingTopic is empty', () => {
    const control = makeControl('', 'a/b/c');
    const result = checkTopicsInboundAreValid(control);
    expect(result).toBeNull();
    expect(control.get('mappingTopic').errors).toEqual({ required: true });
  });

  it('should return null and mark mappingTopicSample invalid when mappingTopicSample is empty', () => {
    const control = makeControl('a/b/c', '');
    const result = checkTopicsInboundAreValid(control);
    expect(result).toBeNull();
    expect(control.get('mappingTopicSample').errors).toEqual({ required: true });
  });

  it('should return null for matching topic and sample', () => {
    const result = checkTopicsInboundAreValid(makeControl('a/b/c', 'a/b/c'));
    expect(result).toBeNull();
  });

  it('should return null when mapping topic uses + wildcard matching sample segment', () => {
    const result = checkTopicsInboundAreValid(makeControl('a/+/c', 'a/device1/c'));
    expect(result).toBeNull();
  });

  it('should return null when mapping topic uses # at end', () => {
    const result = checkTopicsInboundAreValid(makeControl('a/b/#', 'a/b/anything'));
    expect(result).toBeNull();
  });

  it('should return null when # matches a sample with more levels than the topic', () => {
    const result = checkTopicsInboundAreValid(
      makeControl('fridgeNew/#', 'fridgeNew/east/sensor-ny-99')
    );
    expect(result).toBeNull();
  });

  it('should return null when # matches the bare parent topic (zero extra levels)', () => {
    const result = checkTopicsInboundAreValid(makeControl('fridgeNew/#', 'fridgeNew'));
    expect(result).toBeNull();
  });

  it('should return error when sample has fewer levels than the fixed prefix before #', () => {
    const result = checkTopicsInboundAreValid(makeControl('a/b/#', 'a'));
    expect(result).not.toBeNull();
    expect(
      result['MappingTopic_And_MappingTopicSample_Do_Not_Have_Same_Number_Of_Levels_In_Topic_Name']
    ).toBeDefined();
  });

  it('should return error when # topic and sample have mismatching static prefix', () => {
    const result = checkTopicsInboundAreValid(makeControl('a/b/#', 'a/c/d'));
    expect(result).not.toBeNull();
    expect(
      result['MappingTopic_And_MappingTopicSample_Do_Not_Have_Same_Structure_In_Topic_Name']
    ).toBeDefined();
  });

  it('should return error when mapping topic and sample have different number of levels', () => {
    const result = checkTopicsInboundAreValid(makeControl('a/b', 'a/b/c'));
    expect(result).not.toBeNull();
    expect(
      result['MappingTopic_And_MappingTopicSample_Do_Not_Have_Same_Number_Of_Levels_In_Topic_Name']
    ).toBeDefined();
  });

  it('should return error when # appears more than once in mapping topic', () => {
    const result = checkTopicsInboundAreValid(makeControl('a/#/#', 'a/b/c'));
    expect(result).not.toBeNull();
  });

  it('should return error when mapping topic and sample have different static segments', () => {
    const result = checkTopicsInboundAreValid(makeControl('a/b/c', 'a/b/d'));
    expect(result).not.toBeNull();
    expect(
      result['MappingTopic_And_MappingTopicSample_Do_Not_Have_Same_Structure_In_Topic_Name']
    ).toBeDefined();
  });

  it('should also propagate the error onto the mappingTopic control so field-level rendering shows it', () => {
    // Previously only the two `required` checks set errors on the individual control;
    // every other violation (like this one) was returned at the group level only, so
    // Formly's per-field error rendering (which reads the control's own .errors) never
    // showed anything even though the form was correctly marked invalid.
    const control = makeControl('a/b/c', 'a/b/d');
    checkTopicsInboundAreValid(control);
    expect(control.get('mappingTopic').errors).toEqual(
      jasmine.objectContaining({
        MappingTopic_And_MappingTopicSample_Do_Not_Have_Same_Structure_In_Topic_Name: jasmine.anything()
      })
    );
  });

  it('should clear the mappingTopic control error once the topics become valid again', () => {
    const control = makeControl('a/b/c', 'a/b/d');
    checkTopicsInboundAreValid(control);
    expect(control.get('mappingTopic').errors).not.toBeNull();

    control.get('mappingTopicSample').setValue('a/b/c');
    checkTopicsInboundAreValid(control);
    expect(control.get('mappingTopic').errors).toBeNull();
  });
});

// ---------------------------------------------------------------------------
// stripTemplateMetadataTags
// ---------------------------------------------------------------------------

describe('stripTemplateMetadataTags', () => {
  it('should return falsy input unchanged', () => {
    expect(stripTemplateMetadataTags('')).toBe('');
    expect(stripTemplateMetadataTags(undefined)).toBeUndefined();
  });

  it('should strip the whole auto-generated system section up to and including the marker', () => {
    const code =
      '/**\n' +
      ' * @name My Template\n' +
      ' * @description A description\n' +
      ' * @templateType INBOUND_SMART_FUNCTION\n' +
      ' * @defaultTemplate true\n' +
      ' * @internal true\n' +
      ' * @readonly true\n' +
      ' * --- metadata above is auto-generated, add your documentation below ---\n' +
      ' */\n\n' +
      'function onMessage(msg, context) { return []; }\n';

    const result = stripTemplateMetadataTags(code);

    expect(result).not.toContain('@name');
    expect(result).not.toContain('@description');
    expect(result).not.toContain('@templateType');
    expect(result).not.toContain('@defaultTemplate');
    expect(result).not.toContain('@internal');
    expect(result).not.toContain('@readonly');
    expect(result).not.toContain('metadata above is auto-generated');
    expect(result).toContain('function onMessage(msg, context) { return []; }');
  });

  it('should preserve free-form documentation written below the marker', () => {
    const code =
      '/**\n' +
      ' * @name My Template\n' +
      ' * @templateType INBOUND_SMART_FUNCTION\n' +
      ' * --- metadata above is auto-generated, add your documentation below ---\n' +
      ' * Sample payload\n' +
      ' * { "foo": "bar" }\n' +
      ' */\n\n' +
      'function onMessage(msg, context) { return []; }\n';

    const result = stripTemplateMetadataTags(code);

    expect(result).not.toContain('@name');
    expect(result).not.toContain('@templateType');
    expect(result).toContain('Sample payload');
    expect(result).toContain('{ "foo": "bar" }');
    expect(result).toContain('function onMessage(msg, context) { return []; }');
  });

  /**
   * Regression: the system section owns the block's `/**` opener, so cutting up to the marker line
   * deleted it and left the author's sample payload as a dangling `* ... *\/`. Every default
   * Smart Function template ships documentation below the marker, so creating a mapping from one
   * produced code that would not parse.
   */
  it('should keep the documentation block valid JavaScript, not just present', () => {
    const code =
      '/**\n' +
      ' * @name Default template for Smart Function\n' +
      ' * @templateType OUTBOUND_SMART_FUNCTION\n' +
      ' * @readonly true\n' +
      ' * --- metadata above is auto-generated, add your documentation below ---\n' +
      ' *\n' +
      ' * Sample Cumulocity measurement payload (source)\n' +
      ' * { "time": "2025-01-01T12:00:00.000Z" }\n' +
      '*/\n\n' +
      'function onMessage(msg, context) { return []; }\n';

    const result = stripTemplateMetadataTags(code);

    expect(result.startsWith('/**')).toBe(true);
    expect(result).toContain('Sample Cumulocity measurement payload');
    // Balanced delimiters, and no orphaned continuation line before the opener.
    expect((result.match(/\/\*\*/g) ?? []).length).toBe(1);
    expect((result.match(/\*\//g) ?? []).length).toBe(1);
    expect(() => new Function(result)).not.toThrow();
  });

  it('should drop the block entirely when the author wrote no documentation below the marker', () => {
    const code =
      '/**\n' +
      ' * @name My Template\n' +
      ' * --- metadata above is auto-generated, add your documentation below ---\n' +
      ' */\n\n' +
      'function onMessage(msg, context) { return []; }\n';

    const result = stripTemplateMetadataTags(code);

    // Nothing worth keeping, so no empty `/** */` is left behind.
    expect(result).not.toContain('/**');
    expect(result).not.toContain('*/');
    expect(result.trim()).toBe('function onMessage(msg, context) { return []; }');
    expect(() => new Function(result)).not.toThrow();
  });

  it('should keep code that precedes the header intact', () => {
    const code =
      'const before = 1;\n' +
      '/**\n' +
      ' * @name My Template\n' +
      ' * --- metadata above is auto-generated, add your documentation below ---\n' +
      ' * Docs\n' +
      ' */\n' +
      'const after = 2;\n';

    const result = stripTemplateMetadataTags(code);

    expect(result).toContain('const before = 1;');
    expect(result).toContain('const after = 2;');
    expect(result).toContain('Docs');
    expect(() => new Function(result)).not.toThrow();
  });

  it('should fall back to stripping individual system tags when no marker is present (legacy templates)', () => {
    const code =
      '/**\n' +
      ' * @name Legacy Template\n' +
      ' * @description Legacy description\n' +
      ' * @templateType INBOUND_SMART_FUNCTION\n' +
      ' * @defaultTemplate true\n' +
      ' * @internal true\n' +
      ' * @readonly true\n' +
      ' */\n\n' +
      'function onMessage(msg, context) { return []; }\n';

    const result = stripTemplateMetadataTags(code);

    expect(result).not.toContain('@defaultTemplate');
    expect(result).not.toContain('@internal');
    expect(result).not.toContain('@readonly');
    expect(result).not.toContain('@name');
    expect(result).not.toContain('@description');
    expect(result).not.toContain('@templateType');
    expect(result).toContain('function onMessage(msg, context) { return []; }');
  });
});

// ---------------------------------------------------------------------------
// translateValidationErrorCode / buildBackendErrorMessage
// ---------------------------------------------------------------------------

describe('translateValidationErrorCode', () => {
  it('should translate a known backend error code to its friendly message', () => {
    expect(translateValidationErrorCode('Only_One_Multi_Level_Wildcard')).toBe(
      'Only one MultiLevel wildcard "#" is allowed.'
    );
  });

  it('should fall back to a de-slugified version of an unknown code', () => {
    expect(translateValidationErrorCode('Some_Future_Error_Code')).toBe('Some Future Error Code');
  });
});

describe('buildBackendErrorMessage', () => {
  it('should translate and join every code in a structured error response', () => {
    const body = {
      message: 'Mapping validation failed',
      errors: ['Only_One_Multi_Level_Wildcard', 'Source_Template_Must_Be_Valid_JSON']
    };

    const result = buildBackendErrorMessage(body, 'fallback');

    expect(result).toBe(
      'Only one MultiLevel wildcard "#" is allowed.; SourceTemplate must be valid JSON.'
    );
  });

  it('should fall back to body.message when there is no errors array', () => {
    expect(buildBackendErrorMessage({ message: 'Something else failed' }, 'fallback')).toBe(
      'Something else failed'
    );
  });

  it('should fall back to the provided fallback when the body has neither', () => {
    expect(buildBackendErrorMessage({}, 'fallback text')).toBe('fallback text');
    expect(buildBackendErrorMessage(undefined, 'fallback text')).toBe('fallback text');
  });

  it('should ignore an empty errors array and fall back to message', () => {
    expect(buildBackendErrorMessage({ message: 'msg', errors: [] }, 'fallback')).toBe('msg');
  });
});

// ---------------------------------------------------------------------------
// toBackendError
// The structured 422 body used to be flattened into a bare Error, leaving the editor unable to
// do anything but show a toast. These cover that the detail now survives, without changing the
// message any existing handler reads.
// ---------------------------------------------------------------------------

describe('toBackendError', () => {
  it('should produce a MappingValidationError carrying errors and details', () => {
    const body = {
      message: 'Mapping validation failed',
      errors: ['Substitution_Source_Expression_Must_Be_Valid_JSONata'],
      details: [
        {
          code: 'Substitution_Source_Expression_Must_Be_Valid_JSONata',
          field: 'substitutions[2].pathSource',
          index: 2,
          value: 'temperature +',
          reason: 'Expected end of expression'
        }
      ]
    };

    const error = toBackendError(body, 'some message');

    expect(error instanceof MappingValidationError).toBe(true);
    const validationError = error as MappingValidationError;
    expect(validationError.message).toBe('some message');
    expect(validationError.errors).toEqual(['Substitution_Source_Expression_Must_Be_Valid_JSONata']);
    expect(validationError.details[0].index).toBe(2);
    expect(validationError.details[0].reason).toBe('Expected end of expression');
    expect(validationError.hasActionableDetail).toBe(true);
  });

  it('should still be a MappingValidationError when only codes are returned', () => {
    const error = toBackendError(
      { message: 'Mapping validation failed', errors: ['Only_One_Multi_Level_Wildcard'] },
      'some message'
    );

    expect(error instanceof MappingValidationError).toBe(true);
    // Nothing to jump to, so the drawer offers no "Go to problem" for it.
    expect((error as MappingValidationError).hasActionableDetail).toBe(false);
  });

  it('should produce a plain Error for a non-validation failure', () => {
    const error = toBackendError({ message: 'Internal server error' }, 'some message');

    expect(error instanceof MappingValidationError).toBe(false);
    expect(error.message).toBe('some message');
  });
});

// ---------------------------------------------------------------------------
// configurationToYaml / yamlToConfiguration
// Shared by MappingStepperComponent and MappingUnifiedEditorComponent, previously duplicated in
// each (see docs/planning/IMPLEMENTATION-PLAN-STEPPER-UNIFIED-EDITOR-DEDUP.md, Phase 1).
// ---------------------------------------------------------------------------

describe('configurationToYaml / yamlToConfiguration', () => {
  it('round-trips a configuration object through YAML', () => {
    const yaml = configurationToYaml({ host: 'localhost', port: 1883 });
    expect(yaml).toContain('host: localhost');
    expect(yaml).toContain('port: 1883');
    expect(yamlToConfiguration(yaml)).toEqual({ host: 'localhost', port: 1883 });
  });

  it('returns an empty string for an undefined configuration', () => {
    expect(configurationToYaml(undefined)).toBe('');
  });

  it('returns undefined for blank YAML', () => {
    expect(yamlToConfiguration('   ')).toBeUndefined();
    expect(yamlToConfiguration('')).toBeUndefined();
  });

  it('returns undefined for YAML that is not an object (scalar)', () => {
    expect(yamlToConfiguration('just-a-scalar')).toBeUndefined();
  });

  it('returns undefined for invalid YAML instead of throwing', () => {
    expect(yamlToConfiguration('key: : : bad')).toBeUndefined();
  });
});

// ---------------------------------------------------------------------------
// buildTestMapping
// ---------------------------------------------------------------------------

describe('buildTestMapping', () => {
  it('stringifies the source/target templates onto a clone, leaving the original untouched', () => {
    const mapping = makeMapping({ sourceTemplate: '{}', targetTemplate: '{}' });
    const result = buildTestMapping(mapping, { a: 1 }, { b: 2 }, undefined, false);

    expect(result).not.toBe(mapping);
    expect(result.sourceTemplate).toBe(JSON.stringify({ a: 1 }));
    expect(result.targetTemplate).toBe(JSON.stringify({ b: 2 }));
    expect(mapping.sourceTemplate).toBe('{}');
  });

  it('keeps the persisted templates while the editors have not loaded theirs yet', () => {
    const mapping = makeMapping({ sourceTemplate: '{"a":1}', targetTemplate: '{"b":2}' });
    const result = buildTestMapping(mapping, undefined, undefined, undefined, false);

    expect(result.sourceTemplate).toBe('{"a":1}');
    expect(result.targetTemplate).toBe('{"b":2}');
  });

  it('encodes mappingCode as base64 only when includeCode is true and code is present', () => {
    const mapping = makeMapping();
    const withCode = buildTestMapping(mapping, {}, {}, 'export const x = 1;', true);
    expect(withCode.code).toBeDefined();

    const withoutInclude = buildTestMapping(mapping, {}, {}, 'export const x = 1;', false);
    expect(withoutInclude.code).toBeUndefined();

    const noCode = buildTestMapping(mapping, {}, {}, undefined, true);
    expect(noCode.code).toBeUndefined();
  });
});

// ---------------------------------------------------------------------------
// isConnectorSelectionEmpty
// ---------------------------------------------------------------------------

describe('isConnectorSelectionEmpty', () => {
  it('is true for undefined, missing connectors, or an empty array', () => {
    expect(isConnectorSelectionEmpty(undefined)).toBe(true);
    expect(isConnectorSelectionEmpty({ identifier: 'x', connectors: undefined as any })).toBe(true);
    expect(isConnectorSelectionEmpty({ identifier: 'x', connectors: [] })).toBe(true);
  });

  it('is false when at least one connector is selected', () => {
    expect(isConnectorSelectionEmpty({ identifier: 'x', connectors: ['c1'] })).toBe(false);
  });
});

// ---------------------------------------------------------------------------
// tryGetLiveEditorContent / updateTemplatesInEditors
// ---------------------------------------------------------------------------

describe('tryGetLiveEditorContent', () => {
  it('returns undefined for a missing editor', () => {
    expect(tryGetLiveEditorContent(undefined)).toBeUndefined();
  });

  it('returns the editor\'s live content', () => {
    const editor = { get: () => ({ a: 1 }) } as any;
    expect(tryGetLiveEditorContent(editor) as unknown).toEqual({ a: 1 });
  });

  it('falls back to undefined instead of throwing when .get() errors', () => {
    const editor = { get: () => { throw new Error('boom'); } } as any;
    expect(tryGetLiveEditorContent(editor)).toBeUndefined();
  });
});

describe('updateTemplatesInEditors', () => {
  it('prefers what the template step reports over the current value', () => {
    const templateStepRef: TemplateEditorRef = {
      getSourceTemplate: () => ({ step: 'source' }),
      getTargetTemplate: () => ({ step: 'target' })
    };
    const result = updateTemplatesInEditors(templateStepRef, { current: 'source' }, { current: 'target' });
    expect(result as unknown).toEqual({ sourceTemplate: { step: 'source' }, targetTemplate: { step: 'target' } });
  });

  it('falls back to the current value for a side the step cannot report', () => {
    const templateStepRef: TemplateEditorRef = {
      getSourceTemplate: () => undefined,
      getTargetTemplate: () => ({ step: 'target' })
    };
    const result = updateTemplatesInEditors(templateStepRef, { current: 'source' }, { current: 'target' });
    expect(result as unknown).toEqual({ sourceTemplate: { current: 'source' }, targetTemplate: { step: 'target' } });
  });

  it('falls back to the current value when the step is not rendered', () => {
    const result = updateTemplatesInEditors(undefined, { current: 'source' }, { current: 'target' });
    expect(result as unknown).toEqual({ sourceTemplate: { current: 'source' }, targetTemplate: { current: 'target' } });
  });
});

describe('unsaved-changes comparison (captureMappingContentSnapshot / hasMappingContentChanged)', () => {
  const extension = {
    extensionName: 'dynamic-mapper-extension',
    eventName: 'CustomMeasurement',
    fqnClassName: 'x.Y',
    extensionType: 'EXTENSION_INBOUND',
    direction: 'INBOUND'
  } as any;

  const changed = (initial: Mapping, current: Mapping) =>
    hasMappingContentChanged(current, {}, {}, undefined, captureMappingContentSnapshot(initial, {}, {}, undefined));

  it('is unchanged for an identical mapping', () => {
    expect(changed(makeMapping(), makeMapping())).toBeFalse();
  });

  it('detects a real edit', () => {
    expect(changed(makeMapping(), makeMapping({ name: 'Renamed' }))).toBeTrue();
  });

  it('ignores the extension status the editor fills in from the tenant when it opens', () => {
    // A mapping stored without loaded/message (imported sample) gets both added on open.
    const initial = makeMapping({ extension });
    const opened = makeMapping({ extension: { ...extension, loaded: true, message: 'Loaded successfully' } });

    expect(changed(initial, opened)).toBeFalse();
  });

  it('ignores a status change in the other direction too', () => {
    const initial = makeMapping({ extension: { ...extension, loaded: true, message: 'Loaded successfully' } });
    const opened = makeMapping({ extension: { ...extension, loaded: false, message: 'not found' } });

    expect(changed(initial, opened)).toBeFalse();
  });

  it('treats null and a missing property alike (the editor clears extension.parameter from null to undefined)', () => {
    const initial = makeMapping({ extension: { ...extension, parameter: null } as any });
    const opened = makeMapping({ extension: { ...extension, parameter: undefined } as any });

    expect(changed(initial, opened)).toBeFalse();
  });

  it('still detects parameters being set or removed', () => {
    const withParameter = makeMapping({ extension: { ...extension, parameter: { unit: 'C' } } as any });
    const without = makeMapping({ extension: { ...extension, parameter: null } as any });

    expect(changed(without, withParameter)).toBeTrue();
    expect(changed(withParameter, without)).toBeTrue();
  });

  it('still detects a changed extension event', () => {
    const initial = makeMapping({ extension });
    const edited = makeMapping({ extension: { ...extension, eventName: 'CustomAlarm', loaded: true } });

    expect(changed(initial, edited)).toBeTrue();
  });

  describe('describeMappingContentChanges', () => {
    const describeChanges = (initial: Mapping, current: Mapping, source: unknown = {}) =>
      describeMappingContentChanges(current, source, {}, undefined, captureMappingContentSnapshot(initial, {}, {}, undefined));

    it('names a changed mapping property with its old and new value', () => {
      const changes = describeChanges(makeMapping({ name: 'A' }), makeMapping({ name: 'B' }));

      expect(changes).toEqual(['mapping.name: "A" -> "B"']);
    });

    it('names a property the editor added', () => {
      const initial = makeMapping();
      const current = { ...makeMapping(), externalIdType: 'c8y_Serial' } as Mapping;

      expect(describeChanges(initial, current)).toEqual([jasmine.stringMatching(/^mapping\.externalIdType: .* -> "c8y_Serial"$/)]);
    });

    it('names a changed template and reports nothing when nothing differs', () => {
      expect(describeChanges(makeMapping(), makeMapping(), { a: 1 })).toEqual(['source template']);
      expect(describeChanges(makeMapping(), makeMapping())).toEqual([]);
    });
  });
});

describe('applyCodeTemplateSample', () => {
  const template = (overrides: Partial<CodeTemplate> = {}): CodeTemplate =>
    ({
      id: 't',
      name: 'T',
      code: '',
      samplePayload: '{"sensorData":{"temp_val":23.5}}',
      sampleTopic: 'testSmartInbound/sensor-berlin-01',
      ...overrides
    } as CodeTemplate);

  it('seeds the source template and the mapping topic sample for an INBOUND JSON mapping', () => {
    const mapping = makeMapping({ sourceTemplate: '{}', mappingTopicSample: '' });

    applyCodeTemplateSample(mapping, template(), MappingType.JSON, Direction.INBOUND);

    expect(mapping.sourceTemplate).toBe('{"sensorData":{"temp_val":23.5}}');
    expect(mapping.mappingTopicSample).toBe('testSmartInbound/sensor-berlin-01');
  });

  it('seeds the source template and the PUBLISH topic sample for an OUTBOUND mapping', () => {
    const mapping = makeMapping({ direction: Direction.OUTBOUND, sourceTemplate: '{}' });

    applyCodeTemplateSample(mapping, template({ sampleTopic: 'measurements/berlin_01' }), MappingType.JSON, Direction.OUTBOUND);

    expect(mapping.sourceTemplate).toBe('{"sensorData":{"temp_val":23.5}}');
    expect(mapping.publishTopicSample).toBe('measurements/berlin_01');
    expect(mapping.mappingTopicSample).not.toBe('measurements/berlin_01');
  });

  it('seeds the sample for an OUTBOUND ANY_PAYLOAD mapping but not for INBOUND ANY_PAYLOAD', () => {
    const outbound = makeMapping({ direction: Direction.OUTBOUND, sourceTemplate: '{}' });
    applyCodeTemplateSample(outbound, template({ sampleTopic: 'command/berlin_01' }), MappingType.ANY_PAYLOAD, Direction.OUTBOUND);
    expect(outbound.sourceTemplate).toBe('{"sensorData":{"temp_val":23.5}}');
    expect(outbound.publishTopicSample).toBe('command/berlin_01');

    const inbound = makeMapping({ sourceTemplate: '{}', mappingTopicSample: '' });
    applyCodeTemplateSample(inbound, template(), MappingType.ANY_PAYLOAD, Direction.INBOUND);
    expect(inbound.sourceTemplate).toBe('{}');
    expect(inbound.mappingTopicSample).toBe('');
  });

  it('seeds the publish topic from @publishTopic for OUTBOUND only', () => {
    const outbound = makeMapping({ direction: Direction.OUTBOUND, sourceTemplate: '{}', publishTopic: '' });
    applyCodeTemplateSample(outbound, template({ publishTopic: 'command/+' }), MappingType.ANY_PAYLOAD, Direction.OUTBOUND);
    expect(outbound.publishTopic).toBe('command/+');

    const inbound = makeMapping({ sourceTemplate: '{}', mappingTopic: '' });
    applyCodeTemplateSample(inbound, template({ publishTopic: 'command/+' }), MappingType.JSON, Direction.INBOUND);
    expect(inbound.publishTopic).not.toBe('command/+');
  });

  it('seeds the target API from @targetAPI for every mapping type and direction, and ignores an unknown API', () => {
    const outbound = makeMapping({ direction: Direction.OUTBOUND, targetAPI: 'MEASUREMENT' });
    applyCodeTemplateSample(outbound, template({ targetAPI: 'OPERATION' }), MappingType.ANY_PAYLOAD, Direction.OUTBOUND);
    expect(outbound.targetAPI).toBe('OPERATION');

    const inboundBinary = makeMapping({ targetAPI: 'MEASUREMENT', mappingTopic: '' });
    applyCodeTemplateSample(inboundBinary, template({ targetAPI: 'ALARM', mappingTopic: 'a/+' }), MappingType.ANY_PAYLOAD, Direction.INBOUND);
    expect(inboundBinary.targetAPI).toBe('ALARM');
    expect(inboundBinary.mappingTopic).toBe('a/+');

    const unknown = makeMapping({ targetAPI: 'MEASUREMENT' });
    applyCodeTemplateSample(unknown, template({ targetAPI: 'NOPE' }), MappingType.JSON, Direction.INBOUND);
    expect(unknown.targetAPI).toBe('MEASUREMENT');
  });

  it('seeds the execution filter from @filterMapping for OUTBOUND only', () => {
    const outbound = makeMapping({ direction: Direction.OUTBOUND, sourceTemplate: '{}', filterMapping: '' });
    applyCodeTemplateSample(outbound, template({ filterMapping: '$exists(c8y_Command)' }), MappingType.ANY_PAYLOAD, Direction.OUTBOUND);
    expect(outbound.filterMapping).toBe('$exists(c8y_Command)');

    const inbound = makeMapping({ sourceTemplate: '{}', filterMapping: 'true' });
    applyCodeTemplateSample(inbound, template({ filterMapping: '$exists(c8y_Command)' }), MappingType.JSON, Direction.INBOUND);
    expect(inbound.filterMapping).toBe('true');
  });

  it('seeds the mapping topic from @mappingTopic for INBOUND only', () => {
    const inbound = makeMapping({ sourceTemplate: '{}', mappingTopic: '' });
    applyCodeTemplateSample(inbound, template({ mappingTopic: 'testSmartInbound/+' }), MappingType.JSON, Direction.INBOUND);
    expect(inbound.mappingTopic).toBe('testSmartInbound/+');

    const outbound = makeMapping({ direction: Direction.OUTBOUND, sourceTemplate: '{}', mappingTopic: '' });
    applyCodeTemplateSample(outbound, template({ mappingTopic: 'testSmartInbound/+' }), MappingType.JSON, Direction.OUTBOUND);
    expect(outbound.mappingTopic).toBe('');
  });

  it('leaves fields the template does not declare untouched', () => {
    const mapping = makeMapping({ sourceTemplate: '{}', mappingTopicSample: 'keep/me' });

    applyCodeTemplateSample(mapping, template({ samplePayload: undefined, sampleTopic: undefined }), MappingType.JSON, Direction.INBOUND);

    expect(mapping.sourceTemplate).toBe('{}');
    expect(mapping.mappingTopicSample).toBe('keep/me');
  });

  it('does nothing without a template, or for a mapping type that does not take a JSON sample', () => {
    const mapping = makeMapping({ sourceTemplate: '{}', mappingTopicSample: '' });

    applyCodeTemplateSample(mapping, undefined, MappingType.JSON, Direction.INBOUND);
    applyCodeTemplateSample(mapping, template(), MappingType.FLAT_FILE, Direction.INBOUND);

    expect(mapping.sourceTemplate).toBe('{}');
    expect(mapping.mappingTopicSample).toBe('');
  });
});

describe('topicsHaveSameStructure', () => {
  it('lets a trailing # of a mapping topic match any number of further levels', () => {
    expect(topicsHaveSameStructure('a/#', 'a/x/y/z')).toBeTrue();
    expect(topicsHaveSameStructure('a/b/#', 'a/b')).toBeTrue();
    expect(topicsHaveSameStructure('a/b/#', 'a')).toBeFalse();
  });

  it('treats a trailing # of a publish topic as exactly one level', () => {
    expect(topicsHaveSameStructure('a/#', 'a/x', false)).toBeTrue();
    expect(topicsHaveSameStructure('a/#', 'a/x/y', false)).toBeFalse();
  });

  it('compares the fixed levels and the level count', () => {
    expect(topicsHaveSameStructure('a/+/c', 'a/1/c')).toBeTrue();
    expect(topicsHaveSameStructure('a/+/c', 'a/1/d')).toBeFalse();
    expect(topicsHaveSameStructure('a/+/c', 'a/1')).toBeFalse();
  });
});

describe('checkTopicsOutboundAreValid agrees with topicsHaveSameStructure for a trailing #', () => {
  const group = (topic: string, sample: string) =>
    new FormGroup({ publishTopic: new FormControl(topic), publishTopicSample: new FormControl(sample) });

  it('rejects a longer sample, which topicsHaveSameStructure no longer keeps', () => {
    expect(topicsHaveSameStructure('a/#', 'a/x/y', false)).toBeFalse();
    expect(checkTopicsOutboundAreValid(group('a/#', 'a/x/y'))).not.toBeNull();
  });

  it('accepts a sample with one level for the #', () => {
    expect(checkTopicsOutboundAreValid(group('a/#', 'a/x'))).toBeNull();
  });
});

describe('ensureEsmExport', () => {
  const body = 'function onMessage(msg, context) { return []; }\n';

  it('adds the export once when there is none', () => {
    const result = ensureEsmExport(body, 'onMessage');
    expect(result.match(/export\s*\{/g)?.length).toBe(1);
    expect(result).toContain('export { onMessage };');
  });

  it('keeps an export spelled without spaces instead of appending a second one (IN-03 ends this way)', () => {
    const code = body + 'export {onMessage};\n';
    expect(ensureEsmExport(code, 'onMessage')).toBe(code);
  });

  it('keeps an export without a semicolon and a direct export', () => {
    const noSemicolon = body + 'export { onMessage }\n';
    expect(ensureEsmExport(noSemicolon, 'onMessage')).toBe(noSemicolon);
    const direct = 'export function onMessage(msg, context) { return []; }\n';
    expect(ensureEsmExport(direct, 'onMessage')).toBe(direct);
  });

  it('reduces duplicate exports from an agent that kept the old line and added its own to one', () => {
    const code = body + 'export {onMessage};\n\nexport { onMessage };\n';
    const result = ensureEsmExport(code, 'onMessage');
    expect(result.match(/export\s*\{/g)?.length).toBe(1);
    expect(result).toContain('export { onMessage };');
  });

  it('removes a redundant list export when a direct export exists, keeping siblings', () => {
    const code = 'export function onMessage(m) { return []; }\nfunction helper() {}\nexport { onMessage, helper };\n';
    const result = ensureEsmExport(code, 'onMessage');
    expect(result.match(/\bonMessage\b/g)?.length).toBe(1);
    expect(result).toContain('export function onMessage');
    expect(result).toContain('export { helper };');
  });

  it('does not accept aliases to other names or default exports as the onMessage export', () => {
    expect(hasEsmExport('function f() {}\nexport { onMessage as other };\n', 'onMessage')).toBe(false);
    expect(hasEsmExport('export default function onMessage() {}\n', 'onMessage')).toBe(false);
    expect(hasEsmExport('function run() {}\nexport { run as onMessage };\n', 'onMessage')).toBe(true);
    expect(ensureEsmExport('export default function onMessage() {}\n', 'onMessage')).toContain('export { onMessage };');
  });

  it('leaves an export of other names alone', () => {
    const code = body + 'export { onMessage, helper };\n';
    expect(ensureEsmExport(code, 'onMessage')).toBe(code);
  });
});
