/*
 * Copyright (c) 2022-2026 Cumulocity GmbH.
 *
 * SPDX-License-Identifier: Apache-2.0
 */

import { NO_ERRORS_SCHEMA } from '@angular/core';
import { TestBed } from '@angular/core/testing';
import { CellRendererContext } from '@c8y/ngx-components';
import { MessageExplorerPayloadRendererComponent } from './message-explorer-payload.renderer.component';

describe('MessageExplorerPayloadRendererComponent', () => {
  function create(value: string | undefined, item: Record<string, unknown> = {}): MessageExplorerPayloadRendererComponent {
    TestBed.configureTestingModule({
      imports: [MessageExplorerPayloadRendererComponent],
      providers: [{ provide: CellRendererContext, useValue: { value, item } }]
    });
    TestBed.overrideComponent(MessageExplorerPayloadRendererComponent, {
      set: { imports: [], schemas: [NO_ERRORS_SCHEMA], template: '<div></div>' }
    });
    return TestBed.createComponent(MessageExplorerPayloadRendererComponent).componentInstance;
  }

  describe('text payloads', () => {
    it('shows short text unchanged and not as long', () => {
      const c = create('{"a":1}');

      expect(c.isBinary).toBeFalse();
      expect(c.truncated).toBe('{"a":1}');
      expect(c.isLong).toBeFalse();
    });

    it('cuts text longer than 120 characters and marks it long', () => {
      const c = create('x'.repeat(121));

      expect(c.isLong).toBeTrue();
      expect(c.truncated).toBe('x'.repeat(120) + '…');
    });

    it('does not cut text of exactly 120 characters', () => {
      const c = create('y'.repeat(120));

      expect(c.isLong).toBeFalse();
      expect(c.truncated).toBe('y'.repeat(120));
    });

    it('shows an empty string for a missing payload', () => {
      const c = create(undefined);

      expect(c.truncated).toBe('');
      expect(c.isLong).toBeFalse();
    });

    it('labels XML and TEXT payloads but not empty, binary or unknown ones', () => {
      expect(create('x', { payloadType: 'XML' }).textTypeLabel).toBe('XML');
      TestBed.resetTestingModule();
      expect(create('x', { payloadType: 'TEXT' }).textTypeLabel).toBe('TEXT');
      TestBed.resetTestingModule();
      expect(create('x', { payloadType: 'EMPTY' }).textTypeLabel).toBeNull();
      TestBed.resetTestingModule();
      expect(create('x', { payloadType: 'BINARY' }).textTypeLabel).toBeNull();
      TestBed.resetTestingModule();
      expect(create('x').textTypeLabel).toBeNull();
    });

    it('expands JSON into a parsed tree', () => {
      const c = create('{"a":[1,2]}');

      c.toggle();

      expect(c.expanded).toBeTrue();
      expect(c.parsedPayload).toEqual({ isJson: true, parsed: { a: [1, 2] }, raw: '{"a":[1,2]}' });
    });

    it('falls back to the raw text when the payload is not valid JSON', () => {
      const c = create('not json');

      c.toggle();

      expect(c.parsedPayload).toEqual({ isJson: false, parsed: null, raw: 'not json' });
    });

    it('does not try to parse XML or TEXT, even when the text happens to be valid JSON', () => {
      const c = create('{"a":1}', { payloadType: 'TEXT' });

      c.toggle();

      expect(c.parsedPayload).toEqual({ isJson: false, parsed: null, raw: '{"a":1}' });
    });

    it('collapses on the second toggle and keeps the parse result', () => {
      const c = create('[1]');

      c.toggle();
      const first = c.parsedPayload;
      c.toggle();

      expect(c.expanded).toBeFalse();
      expect(c.parsedPayload).toBe(first);
    });
  });

  describe('binary payloads', () => {
    const b64 = (bytes: number[]) => btoa(String.fromCharCode(...bytes));

    it('is binary only when flagged and the value is valid base64', () => {
      expect(create(b64([1, 2]), { binary: true }).isBinary).toBeTrue();
      TestBed.resetTestingModule();
      expect(create('%%%not-base64', { binary: true }).isBinary).toBeFalse();
      TestBed.resetTestingModule();
      expect(create(b64([1, 2]), {}).isBinary).toBeFalse();
    });

    it('reports the decoded byte length and the detected format', () => {
      const c = create(b64([1, 2, 3, 4, 5]), { binary: true, binaryFormat: 'GZIP' });

      expect(c.byteLength).toBe(5);
      expect(c.binaryFormat).toBe('GZIP');
    });

    it('reports no format for an empty binaryFormat', () => {
      expect(create(b64([1]), { binary: true, binaryFormat: '' }).binaryFormat).toBeNull();
    });

    it('previews the UTF-8 text with control bytes replaced by a middle dot', () => {
      const c = create(b64([0x68, 0x69, 0x00, 0x1f, 0x21]), { binary: true });

      expect(c.textPreview).toBe('hi··!');
    });

    it('truncates a long preview to 120 characters plus an ellipsis', () => {
      const c = create(b64(Array(130).fill(0x61)), { binary: true });

      expect(c.textPreview).toBe('a'.repeat(120) + '…');
    });

    it('renders the hex view as offset, hex bytes and an ASCII column per 16 bytes', () => {
      const bytes = [...'ABCDEFGHIJKLMNOP'].map(ch => ch.charCodeAt(0)).concat([0x00, 0xff, 0x7e, 0x7f, 0x20]);
      const c = create(b64(bytes), { binary: true });
      c.view = 'hex';

      const lines = c.viewContent.split('\n');

      expect(lines).toEqual([
        '00000000  41 42 43 44 45 46 47 48 49 4a 4b 4c 4d 4e 4f 50  ABCDEFGHIJKLMNOP',
        '00000010  00 ff 7e 7f 20' + ' '.repeat(47 - 14) + '  ..~. '
      ]);
    });

    it('shows the original base64 in the base64 view and the text in the text view', () => {
      const value = b64([0x6f, 0x6b]);
      const c = create(value, { binary: true });

      expect(c.viewContent).toBe('ok');
      c.view = 'base64';
      expect(c.viewContent).toBe(value);
    });

    it('does not parse JSON when expanding a binary payload', () => {
      const c = create(b64([1]), { binary: true });

      c.toggle();

      expect(c.expanded).toBeTrue();
      expect(c.parsedPayload).toBeNull();
    });
  });
});
