import { Direction, Mapping, MappingType, TransformationType } from '../../shared';
import {
  checkTransformationType,
  expandC8YTemplate,
  expandExternalTemplate,
  isCodeOrExtensionTransformation,
  patchC8YTemplateForTesting,
  reduceSourceTemplate,
  reduceTargetTemplate
} from './template.util';

function makeMapping(overrides: Partial<Mapping> = {}): Mapping {
  return {
    id: 'id',
    identifier: 'identifier',
    name: 'Test',
    direction: Direction.INBOUND,
    targetAPI: 'MEASUREMENT',
    mappingType: MappingType.JSON,
    transformationType: TransformationType.DEFAULT,
    substitutions: [],
    useExternalId: false,
    createNonExistingDevice: false,
    ...overrides
  } as Mapping;
}

// Template is a deeply recursive type; widen results so the compiler does not blow up on assertions.
const expand = (t: unknown, m: Mapping, levels: string[]): any =>
  expandExternalTemplate(t as never, m, levels) as unknown as any;
const expandC8Y = (t: unknown, m: Mapping): any => expandC8YTemplate(t as never, m) as unknown as any;

describe('template.util', () => {
  describe('isCodeOrExtensionTransformation', () => {
    it('is true only for SMART_FUNCTION and EXTENSION_JAVA', () => {
      expect(isCodeOrExtensionTransformation(TransformationType.SMART_FUNCTION)).toBeTrue();
      expect(isCodeOrExtensionTransformation(TransformationType.EXTENSION_JAVA)).toBeTrue();
      expect(isCodeOrExtensionTransformation(TransformationType.DEFAULT)).toBeFalse();
    });
  });

  describe('checkTransformationType', () => {
    it('requires SMART_FUNCTION when the template is an array', () => {
      expect(checkTransformationType(TransformationType.DEFAULT, [1])).toBeFalse();
      expect(checkTransformationType(TransformationType.SMART_FUNCTION, [1])).toBeTrue();
    });

    it('detects a JSON array given as a string, tolerating whitespace', () => {
      expect(checkTransformationType(TransformationType.DEFAULT, '  [1,2] ')).toBeFalse();
      expect(checkTransformationType(TransformationType.SMART_FUNCTION, '[{"a":1}]')).toBeTrue();
    });

    it('does not treat objects, broken or empty strings as arrays', () => {
      expect(checkTransformationType(TransformationType.DEFAULT, { a: 1 })).toBeTrue();
      expect(checkTransformationType(TransformationType.DEFAULT, '{"a":1}')).toBeTrue();
      expect(checkTransformationType(TransformationType.DEFAULT, '[1,')).toBeTrue();
      expect(checkTransformationType(TransformationType.DEFAULT, '   ')).toBeTrue();
      expect(checkTransformationType(TransformationType.DEFAULT, undefined)).toBeTrue();
    });
  });

  describe('expandExternalTemplate', () => {
    it('returns arrays unchanged', () => {
      const arr = [{ a: 1 }];
      expect(expand(arr, makeMapping(), ['a'])).toBe(arr);
    });

    it('returns the template unchanged for code transformations', () => {
      const tpl = { a: 1 };
      const m = makeMapping({ transformationType: TransformationType.SMART_FUNCTION });
      expect(expand(tpl, m, ['a'])).toBe(tpl);
    });

    it('adds topic levels and a sample key for inbound', () => {
      const result = expand({ a: 1 }, makeMapping(), ['x', 'y']);
      expect(result).toEqual({ a: 1, _TOPIC_LEVEL_: ['x', 'y'], _CONTEXT_DATA_: { key: 'key-sample' } });
    });

    it('prefers a key already present in the inbound template', () => {
      const result = expand({ _CONTEXT_DATA_: { key: 'real' } }, makeMapping(), []);
      expect(result['_CONTEXT_DATA_']).toEqual({ key: 'real' });
    });

    it('adds method, retain and publishTopic for outbound and ignores an existing key', () => {
      const m = makeMapping({ direction: Direction.OUTBOUND, publishTopic: 'out/t' });
      const result = expand({ _CONTEXT_DATA_: { key: 'real' } }, m, ['l']);
      expect(result['_CONTEXT_DATA_']).toEqual({
        key: 'key-sample',
        method: 'POST',
        retain: false,
        publishTopic: 'out/t'
      });
    });

    it('handles an undefined template', () => {
      expect(expand(undefined, makeMapping(), ['l'])).toEqual({
        _TOPIC_LEVEL_: ['l'],
        _CONTEXT_DATA_: { key: 'key-sample' }
      });
    });
  });

  describe('expandC8YTemplate', () => {
    it('returns code transformation templates unchanged', () => {
      const tpl = { a: 1 };
      const m = makeMapping({ transformationType: TransformationType.EXTENSION_JAVA });
      expect(expandC8Y(tpl, m)).toBe(tpl);
    });

    it('uses c8ySourceId identity and context data for inbound without external id', () => {
      const result = expandC8Y({ a: 1 }, makeMapping({ targetAPI: 'EVENT' }));
      expect(result).toEqual({
        a: 1,
        _IDENTITY_: { c8ySourceId: '909090' },
        _CONTEXT_DATA_: { api: 'EVENT', processingMode: 'PERSISTENT' }
      });
    });

    it('uses externalId identity when useExternalId is set', () => {
      const result = expandC8Y({}, makeMapping({ useExternalId: true }));
      expect(result['_IDENTITY_']).toEqual({ externalId: 'any_SerialNumber' });
    });

    it('adds device name and type when devices are created', () => {
      const result = expandC8Y({}, makeMapping({ createNonExistingDevice: true }));
      expect(result['_CONTEXT_DATA_']).toEqual({
        api: 'MEASUREMENT',
        processingMode: 'PERSISTENT',
        deviceName: 'generatedDevice',
        deviceType: 'c8y_GeneratedDeviceType'
      });
    });

    it('adds attachment properties for events with attachment', () => {
      const result = expandC8Y({}, makeMapping({ eventWithAttachment: true }));
      expect(result['_CONTEXT_DATA_']).toEqual({
        api: 'MEASUREMENT',
        processingMode: 'PERSISTENT',
        attachmentName: 'TestImage.jpeg',
        attachmentType: 'image/jpeg',
        attachmentData: ''
      });
    });

    it('adds no context data for outbound and keeps the c8ySourceId identity', () => {
      const result = expandC8Y({ a: 1 }, makeMapping({ direction: Direction.OUTBOUND }));
      expect(result).toEqual({ a: 1, _IDENTITY_: { c8ySourceId: '909090' } });
    });

    it('does not mutate the input template', () => {
      const tpl = { a: 1 };
      expandC8YTemplate(tpl, makeMapping());
      expect(tpl).toEqual({ a: 1 });
    });
  });

  describe('patchC8YTemplateForTesting', () => {
    it('sets a random identifier at the API identifier path plus identity and publish topic', () => {
      const tpl: Record<string, unknown> = {};
      patchC8YTemplateForTesting(tpl, makeMapping({ publishTopic: 'p/t' }));
      const id = (tpl['source'] as { id: string }).id;
      expect(id).toMatch(/\S+/);
      expect(tpl['_IDENTITY_']).toEqual({ c8ySourceId: id });
      expect(tpl['_CONTEXT_DATA_']).toEqual({ publishTopic: 'p/t' });
    });

    it('uses the flat identifier path of the INVENTORY API', () => {
      const tpl: Record<string, unknown> = {};
      patchC8YTemplateForTesting(tpl, makeMapping({ targetAPI: 'INVENTORY' }));
      expect(tpl['id']).toBeDefined();
      expect(tpl['source']).toBeUndefined();
    });

    it('sets only the identifier for code transformations', () => {
      const tpl: Record<string, unknown> = {};
      patchC8YTemplateForTesting(tpl, makeMapping({ transformationType: TransformationType.SMART_FUNCTION }));
      expect(Object.keys(tpl)).toEqual(['source']);
    });
  });

  describe('reduce templates', () => {
    const full = () => ({ a: 1, _IDENTITY_: { x: 1 }, _CONTEXT_DATA_: {}, _TOPIC_LEVEL_: [] });

    it('reduceSourceTemplate strips tokens unless patched is requested', () => {
      expect(reduceSourceTemplate(full(), false)).toBe('{"a":1}');
      expect(reduceSourceTemplate(full(), true)).toBe(JSON.stringify(full()));
    });

    it('reduceTargetTemplate strips tokens unless already patched', () => {
      expect(reduceTargetTemplate(full(), false)).toBe('{"a":1}');
      expect(reduceTargetTemplate(full(), true)).toBe(JSON.stringify(full()));
    });

    it('reduceTargetTemplate tolerates an undefined template', () => {
      expect(reduceTargetTemplate(undefined, false)).toBeUndefined();
    });
  });
});
