/*
 * Copyright (c) 2022-2026 Cumulocity GmbH.
 *
 * SPDX-License-Identifier: Apache-2.0
 */

import { NO_ERRORS_SCHEMA } from '@angular/core';
import { fakeAsync, flushMicrotasks, TestBed } from '@angular/core/testing';
import { ActivatedRoute, Router } from '@angular/router';
import { AlertService, BottomDrawerService } from '@c8y/ngx-components';
import { TranslateService } from '@ngx-translate/core';
import { ConnectorConfigurationService } from '../../shared/service/connector-configuration.service';
import { Direction, MappingType, TransformationType } from '../../shared';
import { ExplorerMappingHandoffService } from '../core/explorer-mapping-handoff.service';
import { ExplorerMappingContextService } from './explorer-mapping-context.service';
import { EXPLORER_SESSION_STORAGE_KEY, readStoredExplorerSession } from './explorer-session-store';
import { ExplorerStartResult } from './message-explorer-drawer.component';
import { IndexedMessage, MessageExplorerComponent } from './message-explorer.component';
import {
  ExplorerMessage,
  MessageExplorerService,
  SessionExpiredError
} from './message-explorer.service';

function msg(over: Partial<ExplorerMessage> = {}): ExplorerMessage {
  return {
    topic: 't/1',
    connectorIdentifier: 'c1',
    connectorName: 'Conn',
    receivedAt: 1000,
    payload: '{}',
    binary: false,
    direction: 'INBOUND',
    ...over
  };
}

describe('MessageExplorerComponent', () => {
  let explorer: jasmine.SpyObj<MessageExplorerService>;
  let alert: jasmine.SpyObj<AlertService>;
  let drawers: jasmine.SpyObj<BottomDrawerService>;
  let router: jasmine.SpyObj<Router>;
  let context: jasmine.SpyObj<ExplorerMappingContextService>;
  let connectorConfig: jasmine.SpyObj<ConnectorConfigurationService>;
  let countdown: { start: jasmine.Spy; stop: jasmine.Spy; reset: jasmine.Spy };
  let handoff: ExplorerMappingHandoffService;

  function create(): MessageExplorerComponent {
    const c = TestBed.createComponent(MessageExplorerComponent).componentInstance;
    Object.assign(c, { countdownIntervalComponent: () => countdown });
    return c;
  }

  const startResult: ExplorerStartResult = {
    connectorIdentifier: 'c1',
    connectorName: 'Conn',
    topic: 'a/#',
    maxMessages: 20,
    sessionTTLMinutes: 5,
    direction: 'INBOUND'
  };

  function setDrawerResult(result: ExplorerStartResult | null): void {
    drawers.openDrawer.and.returnValue({ instance: { result: Promise.resolve(result) } } as never);
  }

  /** A component with a running session "s1" and the given messages already shown. */
  async function withSession(messages: ExplorerMessage[] = []): Promise<MessageExplorerComponent> {
    explorer.startSession.and.resolveTo({ sessionId: 's1' });
    const c = create();
    setDrawerResult(startResult);
    await c.onOpenDrawer();
    explorer.poll.and.resolveTo({ messages, subscriptionWarning: null });
    await c.onCountdownEnded();
    countdown.start.calls.reset();
    countdown.stop.calls.reset();
    countdown.reset.calls.reset();
    alert.warning.calls.reset();
    return c;
  }

  beforeEach(() => {
    localStorage.removeItem(EXPLORER_SESSION_STORAGE_KEY);
    explorer = jasmine.createSpyObj<MessageExplorerService>('MessageExplorerService', [
      'poll', 'startSession', 'stopSession', 'clearMessages'
    ]);
    explorer.stopSession.and.resolveTo();
    explorer.clearMessages.and.resolveTo();
    alert = jasmine.createSpyObj<AlertService>('AlertService', ['success', 'warning', 'danger', 'info', 'add']);
    drawers = jasmine.createSpyObj<BottomDrawerService>('BottomDrawerService', ['openDrawer']);
    router = jasmine.createSpyObj<Router>('Router', ['navigate']);
    context = jasmine.createSpyObj<ExplorerMappingContextService>('Ctx', [
      'resolveSubscriptionSuggestions', 'inferTargetAPIFromTopic', 'resolvePublishTopics'
    ]);
    context.resolvePublishTopics.and.resolveTo({ publishTopic: undefined, publishTopicSample: undefined } as never);
    connectorConfig = jasmine.createSpyObj<ConnectorConfigurationService>('CCS', [
      'getCurrentPollingIntervalValue', 'getAvailablePollingIntervals', 'setPollingInterval'
    ]);
    connectorConfig.getCurrentPollingIntervalValue.and.returnValue(5000);
    connectorConfig.getAvailablePollingIntervals.and.returnValue([{ label: '5s', value: 5000 }] as never);
    countdown = jasmine.createSpyObj('Countdown', ['start', 'stop', 'reset']);
    const translate = jasmine.createSpyObj<TranslateService>('Translate', ['instant']);
    translate.instant.and.callFake(((key: string, params?: Record<string, unknown>) =>
      Object.entries(params ?? {}).reduce((s, [k, v]) => s.replace(`{{${k}}}`, String(v)), key)) as never);

    TestBed.configureTestingModule({
      imports: [MessageExplorerComponent],
      providers: [
        { provide: MessageExplorerService, useValue: explorer },
        { provide: AlertService, useValue: alert },
        { provide: BottomDrawerService, useValue: drawers },
        { provide: Router, useValue: router },
        { provide: ActivatedRoute, useValue: {} },
        { provide: ExplorerMappingContextService, useValue: context },
        { provide: ConnectorConfigurationService, useValue: connectorConfig },
        { provide: TranslateService, useValue: translate }
      ]
    });
    TestBed.overrideComponent(MessageExplorerComponent, {
      set: { imports: [], providers: [], schemas: [NO_ERRORS_SCHEMA], template: '<div></div>' }
    });
    handoff = TestBed.inject(ExplorerMappingHandoffService);
  });

  afterEach(() => localStorage.removeItem(EXPLORER_SESSION_STORAGE_KEY));

  describe('resuming a stored session', () => {
    const stored = {
      sessionId: 'old', connectorName: 'K', sessionConnectorIdentifier: 'k1', sessionTopic: 'x/#',
      sessionDirection: 'OUTBOUND', sessionMaxMessages: 7, sessionTTLMinutes: 3, sessionDeviceType: 'dt',
      sessionSourceId: '42', sessionDeviceName: 'dev', sessionDeviceTypeFilter: 'flt'
    };

    it('restores the session fields and shows the polled messages newest first with fresh seqNos', fakeAsync(() => {
      localStorage.setItem(EXPLORER_SESSION_STORAGE_KEY, JSON.stringify(stored));
      explorer.poll.and.resolveTo({ messages: [msg({ topic: 'a' }), msg({ topic: 'b' })], subscriptionWarning: 'w' });
      const c = create();

      c.ngOnInit();
      flushMicrotasks();

      expect(explorer.poll).toHaveBeenCalledOnceWith('old');
      expect(c.sessionId).toBe('old');
      expect(c.sessionDirection).toBe('OUTBOUND');
      expect(c.sessionMaxMessages).toBe(7);
      expect(c.sessionSourceId).toBe('42');
      expect(c.sessionSubscriptionWarning).toBe('w');
      expect(c.messages.map(m => [m.topic, m.seqNo, m.id])).toEqual([['b', 2, 2], ['a', 1, 1]]);
    }));

    it('drops an expired stored session silently', fakeAsync(() => {
      localStorage.setItem(EXPLORER_SESSION_STORAGE_KEY, JSON.stringify(stored));
      explorer.poll.and.rejectWith(new SessionExpiredError('old'));
      spyOn(console, 'warn');
      const c = create();

      c.ngOnInit();
      flushMicrotasks();

      expect(c.sessionId).toBeNull();
      expect(readStoredExplorerSession()).toBeNull();
      expect(console.warn).not.toHaveBeenCalled();
    }));

    it('drops the stored session and logs when resuming fails for another reason', fakeAsync(() => {
      localStorage.setItem(EXPLORER_SESSION_STORAGE_KEY, JSON.stringify(stored));
      explorer.poll.and.rejectWith(new Error('network'));
      spyOn(console, 'warn');
      const c = create();

      c.ngOnInit();
      flushMicrotasks();

      expect(c.sessionId).toBeNull();
      expect(readStoredExplorerSession()).toBeNull();
      expect(console.warn).toHaveBeenCalledOnceWith('Explorer session resume failed:', jasmine.any(Error));
    }));

    it('does not poll when nothing is stored', fakeAsync(() => {
      create().ngOnInit();
      flushMicrotasks();

      expect(explorer.poll).not.toHaveBeenCalled();
    }));

    it('loads the polling intervals from the connector configuration', () => {
      const c = create();

      c.ngOnInit();

      expect(c.intervals).toEqual([{ label: '5s', value: 5000 }] as never);
      expect(c.currentPollingInterval).toBe(5000);
    });

    it('persists a changed refresh interval and ignores a cleared one', () => {
      const c = create();
      c.ngOnInit();

      c.toggleIntervalForm.get('refreshInterval')!.setValue(10000);
      c.toggleIntervalForm.get('refreshInterval')!.setValue(null);

      expect(connectorConfig.setPollingInterval).toHaveBeenCalledOnceWith(10000);
      expect(c.currentPollingInterval).toBe(10000);
    });

    it('stops reacting to interval changes once destroyed', () => {
      const c = create();
      c.ngOnInit();

      c.ngOnDestroy();
      c.toggleIntervalForm.get('refreshInterval')!.setValue(30000);

      expect(connectorConfig.setPollingInterval).not.toHaveBeenCalled();
    });
  });

  describe('starting and updating sessions', () => {
    it('starts the session chosen in the drawer and persists it', async () => {
      explorer.startSession.and.resolveTo({ sessionId: 's9' });
      const c = create();
      setDrawerResult({ ...startResult, sourceId: '7', deviceName: 'dev', deviceTypeFilter: 'f', deviceType: 'dt' });

      await c.onOpenDrawer();

      expect(explorer.startSession).toHaveBeenCalledOnceWith({
        connectorIdentifier: 'c1', topic: 'a/#', maxMessages: 20, sessionTTLMinutes: 5,
        direction: 'INBOUND', sourceId: '7', deviceType: 'f'
      });
      expect(c.sessionId).toBe('s9');
      expect(c.connectorName).toBe('Conn');
      expect(c.sessionDeviceName).toBe('dev');
      expect(readStoredExplorerSession()).toEqual(jasmine.objectContaining({ sessionId: 's9', sessionTopic: 'a/#' }));
      expect(countdown.start).toHaveBeenCalledTimes(1);
      expect(alert.add).not.toHaveBeenCalled();
    });

    it('does nothing when the drawer is dismissed', async () => {
      const c = create();
      setDrawerResult(null);

      await c.onOpenDrawer();

      expect(explorer.startSession).not.toHaveBeenCalled();
      expect(c.sessionId).toBeNull();
    });

    it('stops the running session before starting the next one, ignoring a failed stop', async () => {
      const c = await withSession();
      explorer.stopSession.and.rejectWith(new Error('gone'));
      explorer.startSession.and.resolveTo({ sessionId: 's2' });
      setDrawerResult(startResult);

      await c.onOpenDrawer();

      expect(explorer.stopSession).toHaveBeenCalledOnceWith('s1');
      expect(c.sessionId).toBe('s2');
    });

    it('warns with the backend reason when the topic subscription failed (start wording)', async () => {
      explorer.startSession.and.resolveTo({ sessionId: 's1', subscriptionWarning: 'not connected' });
      const c = create();
      setDrawerResult(startResult);

      await c.onOpenDrawer();

      expect(alert.warning).toHaveBeenCalledOnceWith(
        'Explorer session started, but subscribing to the topic failed: not connected');
      expect(c.sessionSubscriptionWarning).toBe('not connected');
    });

    it('reports a failed start and keeps no session', async () => {
      explorer.startSession.and.rejectWith(new Error('HTTP 500'));
      const c = create();
      setDrawerResult(startResult);

      await c.onOpenDrawer();

      expect(alert.danger).toHaveBeenCalledOnceWith('Failed to start explorer session: HTTP 500');
      expect(c.sessionId).toBeNull();
      expect(readStoredExplorerSession()).toBeNull();
    });

    it('does not open the edit drawer without a session', async () => {
      const c = create();

      await c.onEditSession();

      expect(drawers.openDrawer).not.toHaveBeenCalled();
    });

    it('opens the drawer pre-filled with the running session and confirms the update', async () => {
      const c = await withSession();
      c.sessionSourceId = '5';
      explorer.startSession.and.resolveTo({ sessionId: 's2' });
      setDrawerResult({ ...startResult, topic: 'new/#' });

      await c.onEditSession();

      expect(drawers.openDrawer.calls.mostRecent().args[1]).toEqual({
        initialState: {
          activeSessionId: 's1',
          editSnapshot: {
            connectorIdentifier: 'c1', topic: 'a/#', maxMessages: 20, sessionTTLMinutes: 5,
            direction: 'INBOUND', sourceId: '5', deviceName: undefined, deviceTypeFilter: undefined
          }
        }
      } as never);
      expect(c.sessionTopic).toBe('new/#');
      expect(alert.add).toHaveBeenCalledOnceWith(jasmine.objectContaining({ text: 'Explorer session updated.', type: 'success' }));
    });

    it('uses the update wording for subscription warnings and failures when editing', async () => {
      const c = await withSession();
      explorer.startSession.and.resolveTo({ sessionId: 's2', subscriptionWarning: 'bad' });
      setDrawerResult(startResult);
      await c.onEditSession();
      expect(alert.warning).toHaveBeenCalledOnceWith('Explorer session updated, but subscribing to the topic failed: bad');

      explorer.startSession.and.rejectWith(new Error('boom'));
      setDrawerResult(startResult);
      await c.onEditSession();
      expect(alert.danger).toHaveBeenCalledOnceWith('Failed to update explorer session: boom');
    });

    it('leaves the session unchanged when the edit drawer is dismissed', async () => {
      const c = await withSession();
      setDrawerResult(null);

      await c.onEditSession();

      expect(explorer.stopSession).not.toHaveBeenCalled();
      expect(c.sessionId).toBe('s1');
    });
  });

  describe('polling', () => {
    it('assigns increasing seqNos to new messages and keeps the numbers of ones it has seen', async () => {
      const c = await withSession([msg({ receivedAt: 1, topic: 'a' }), msg({ receivedAt: 2, topic: 'b' })]);
      expect(c.messages.map(m => m.seqNo)).toEqual([2, 1]);

      // Backend dropped "a" from its buffer and added "c".
      explorer.poll.and.resolveTo({
        messages: [msg({ receivedAt: 2, topic: 'b' }), msg({ receivedAt: 3, topic: 'c' })],
        subscriptionWarning: null
      });
      await c.onCountdownEnded();

      expect(c.messages.map(m => [m.topic, m.seqNo])).toEqual([['c', 3], ['b', 2]]);
    });

    it('resets the countdown and does not poll without a session', async () => {
      const c = create();

      await c.onCountdownEnded();

      expect(countdown.reset).toHaveBeenCalledTimes(1);
      expect(explorer.poll).not.toHaveBeenCalled();
    });

    it('shows the optional columns only while a message carries a value for them', async () => {
      const c = await withSession([msg()]);
      expect(c.columns.map(col => col.name)).not.toContain('clientId');
      expect(c.columns.map(col => col.name)).not.toContain('key');

      explorer.poll.and.resolveTo({ messages: [msg({ receivedAt: 2000, clientId: 'cl1', key: '' })], subscriptionWarning: null });
      await c.onCountdownEnded();

      expect(c.columns.map(col => col.name)).toContain('clientId');
      expect(c.columns.map(col => col.name)).not.toContain('key');
    });

    it('resets the UI and warns when the backend session expired', async () => {
      const c = await withSession([msg()]);
      explorer.poll.and.rejectWith(new SessionExpiredError('s1'));

      await c.onCountdownEnded();

      expect(c.sessionId).toBeNull();
      expect(c.messages).toEqual([]);
      expect(c.connectorName).toBe('');
      expect(countdown.stop).toHaveBeenCalledTimes(1);
      expect(readStoredExplorerSession()).toBeNull();
      expect(alert.warning).toHaveBeenCalledOnceWith('Explorer session has expired. Start a new session.');
    });

    it('keeps the session and messages on a transient poll error', async () => {
      const c = await withSession([msg()]);
      spyOn(console, 'warn');
      explorer.poll.and.rejectWith(new Error('timeout'));

      await c.onCountdownEnded();

      expect(c.sessionId).toBe('s1');
      expect(c.messages.length).toBe(1);
      expect(alert.warning).not.toHaveBeenCalled();
      expect(console.warn).toHaveBeenCalledOnceWith('Explorer poll error:', jasmine.any(Error));
    });

    it('starts the countdown only while a session exists and automatic refresh is on', async () => {
      const c = create();
      c.currentPollingInterval = 8000;
      c.startCountdown();
      expect(countdown.start).not.toHaveBeenCalled();
      expect(c.nextTriggerCountdown$.getValue()).toBe(8000);

      const running = await withSession();
      running.startCountdown();
      expect(countdown.start).toHaveBeenCalledTimes(1);
    });

    it('follows the automatic-refresh checkbox', async () => {
      const c = await withSession();

      c.trackUserClickOnIntervalToggle({ target: { checked: false } } as unknown as Event);
      expect(countdown.stop).toHaveBeenCalledTimes(1);
      c.startCountdown();
      expect(countdown.start).not.toHaveBeenCalled();

      c.trackUserClickOnIntervalToggle({ target: { checked: true } } as unknown as Event);
      expect(countdown.start).toHaveBeenCalledTimes(1);
    });

    it('does not start the countdown on re-enabling refresh when there is no session', () => {
      const c = create();

      c.trackUserClickOnIntervalToggle({ target: { checked: true } } as unknown as Event);

      expect(countdown.start).not.toHaveBeenCalled();
    });
  });

  describe('pause, stop and clear', () => {
    it('pauses by stopping the countdown and resumes by restarting it', async () => {
      const c = await withSession();

      c.onTogglePause();
      expect(c.paused).toBeTrue();
      expect(countdown.stop).toHaveBeenCalledTimes(1);

      c.onTogglePause();
      expect(c.paused).toBeFalse();
      expect(countdown.start).toHaveBeenCalledTimes(1);
    });

    it('stops the session, restores defaults and forgets the stored session', async () => {
      const c = await withSession([msg()]);
      c.sessionMaxMessages = 99;

      await c.onStopSession();

      expect(explorer.stopSession).toHaveBeenCalledOnceWith('s1');
      expect(c.sessionId).toBeNull();
      expect(c.messages).toEqual([]);
      expect(c.sessionMaxMessages).toBe(50);
      expect(c.sessionTTLMinutes).toBe(10);
      expect(c.sessionDirection).toBe('INBOUND');
      expect(readStoredExplorerSession()).toBeNull();
      expect(countdown.stop).toHaveBeenCalledTimes(1);
      expect(alert.add).toHaveBeenCalledWith(jasmine.objectContaining({ text: 'Explorer session stopped.', type: 'info' }));
    });

    it('stop is a no-op without a session', async () => {
      const c = create();

      await c.onStopSession();

      expect(explorer.stopSession).not.toHaveBeenCalled();
    });

    it('clears the buffer on the backend and locally, even if the backend call fails', async () => {
      const c = await withSession([msg()]);
      explorer.clearMessages.and.rejectWith(new Error('x'));

      await c.onClear();

      expect(explorer.clearMessages).toHaveBeenCalledOnceWith('s1');
      expect(c.messages).toEqual([]);
    });

    it('clears only locally without a session', async () => {
      const c = create();
      c.messages = [{ ...msg(), id: 1, seqNo: 1 }];

      await c.onClear();

      expect(explorer.clearMessages).not.toHaveBeenCalled();
      expect(c.messages).toEqual([]);
    });
  });

  describe('creating a mapping from captured messages', () => {
    function typeChoice(over: Record<string, unknown> = {}): void {
      drawers.openDrawer.and.returnValue({
        instance: {
          result: Promise.resolve({
            mappingType: MappingType.JSON,
            transformationType: TransformationType.JSONATA,
            ...over
          })
        }
      } as never);
    }

    it('hands an inbound message to the grid and navigates to the inbound mappings', async () => {
      const c = await withSession();
      typeChoice();

      await c.onCreateMappingFromMessage(msg({ topic: 'sensors/1', payload: '{"a":1}', key: 'k', clientId: 'cl', connectorType: 'KAFKA' }));

      expect(drawers.openDrawer.calls.mostRecent().args[1]).toEqual({
        initialState: { direction: Direction.INBOUND, preferredMappingType: undefined }
      } as never);
      const pending = handoff.consume()!;
      expect(pending.topic).toBe('sensors/1');
      expect(pending.sessionTopic).toBe('a/#');
      expect(pending.payload).toBe('{"a":1}');
      expect(pending.key).toBe('k');
      expect(pending.connectorType).toBe('KAFKA');
      expect(pending.mappingType).toBe(MappingType.JSON);
      expect(pending.subscriptionSuggestions).toBeUndefined();
      expect(pending.targetAPI).toBeUndefined();
      expect(router.navigate).toHaveBeenCalledOnceWith(['../inbound'], jasmine.objectContaining({}));
      expect(context.resolveSubscriptionSuggestions).not.toHaveBeenCalled();
    });

    it('preselects Any Payload for a raw payload', async () => {
      const c = create();
      typeChoice();

      await c.onCreateMappingFromMessage(msg({ binary: true }));

      expect(drawers.openDrawer.calls.mostRecent().args[1]).toEqual({
        initialState: { direction: Direction.INBOUND, preferredMappingType: MappingType.ANY_PAYLOAD }
      } as never);
    });

    it('resolves target API, publish topics and subscription suggestions for an outbound message', async () => {
      const c = await withSession();
      typeChoice();
      context.inferTargetAPIFromTopic.and.returnValue('EVENT');
      context.resolvePublishTopics.and.resolveTo({ publishTopic: 'pub/', publishTopicSample: 'pub/1' } as never);
      context.resolveSubscriptionSuggestions.and.resolveTo({ deviceType: 'dt', groups: [] } as never);

      await c.onCreateMappingFromMessage(msg({ direction: 'OUTBOUND', topic: 'EVENT/CREATE', sourceId: '77' }));

      expect(context.inferTargetAPIFromTopic).toHaveBeenCalledOnceWith('EVENT/CREATE');
      expect(context.resolvePublishTopics).toHaveBeenCalledOnceWith('EVENT', '77');
      expect(context.resolveSubscriptionSuggestions).toHaveBeenCalledOnceWith('77', null, null);
      const pending = handoff.consume()!;
      expect(pending.targetAPI).toBe('EVENT');
      expect(pending.publishTopic).toBe('pub/');
      expect(pending.publishTopicSample).toBe('pub/1');
      expect(pending.subscriptionSuggestions).toEqual({ deviceType: 'dt', groups: [] } as never);
      expect(router.navigate).toHaveBeenCalledOnceWith(['../outbound'], jasmine.objectContaining({}));
    });

    it('does nothing when the type drawer is dismissed, rejected or returns a string', async () => {
      const c = create();
      for (const outcome of [Promise.resolve(undefined), Promise.resolve('cancel'), Promise.reject(new Error('closed'))]) {
        drawers.openDrawer.and.returnValue({ instance: { result: outcome } } as never);
        await c.onCreateMappingFromMessage(msg());
      }

      expect(handoff.consume()).toBeNull();
      expect(router.navigate).not.toHaveBeenCalled();
    });

    it('passes extra samples only when the mapping is generated with AI', async () => {
      const c = create();
      const extra = msg({ topic: 'x', payload: 'p2', key: 'k2' });
      typeChoice({ generateSmartFunctionWithAI: true });

      await c.onCreateMappingFromMessage(msg(), [extra]);

      expect(handoff.consume()!.additionalMessages).toEqual([
        { topic: 'x', payload: 'p2', binary: false, key: 'k2', metadata: undefined }
      ]);
      expect(alert.info).not.toHaveBeenCalled();
    });

    it('tells the user that only the first message is used without AI generation', async () => {
      const c = create();
      typeChoice();

      await c.onCreateMappingFromMessage(msg(), [msg({ topic: 'x' })]);

      expect(alert.info).toHaveBeenCalledOnceWith(
        'Only the first selected message is used, because the mapping is not generated with AI.');
      expect(handoff.consume()!.additionalMessages).toBeUndefined();
    });

    it('uses the oldest selected message as the primary sample', async () => {
      const c = create();
      typeChoice({ generateSmartFunctionWithAI: true });

      await c.onCreateMappingFromMessages([
        { ...msg({ topic: 'late', receivedAt: 30 }), id: 1, seqNo: 1 },
        { ...msg({ topic: 'early', receivedAt: 10 }), id: 2, seqNo: 2 },
        { ...msg({ topic: 'mid', receivedAt: 20 }), id: 3, seqNo: 3 }
      ]);

      const pending = handoff.consume()!;
      expect(pending.topic).toBe('early');
      expect(pending.additionalMessages!.map(m => m.topic)).toEqual(['mid', 'late']);
    });

    it('rejects a selection of a single message or of mixed payload types with a warning', async () => {
      const c = create();
      const json = { ...msg(), id: 1, seqNo: 1 };
      const bin = { ...msg({ binary: true }), id: 2, seqNo: 2 };

      await c.onCreateMappingFromMessages([json]);
      await c.onCreateMappingFromMessages([json, bin]);

      expect(alert.warning).toHaveBeenCalledTimes(2);
      expect(alert.warning.calls.mostRecent().args[0])
        .toBe('Select between 2 and 5 messages of the same type, for example only JSON or only binary.');
      expect(drawers.openDrawer).not.toHaveBeenCalled();
    });

    describe('bulk action', () => {
      async function shown(messages: ExplorerMessage[]): Promise<MessageExplorerComponent> {
        return withSession(messages);
      }

      it('is offered for 2 to 5 same-type inbound messages, selected by id', async () => {
        const c = await shown(Array.from({ length: 6 }, (_, i) => msg({ receivedAt: i, topic: `t${i}` })));
        const ids = c.messages.map(m => m.id);
        const show = c.bulkActionControls[0].showIf!;

        expect(show([ids[0]] as never)).toBeFalse();
        expect(show(ids.slice(0, 2) as never)).toBeTrue();
        expect(show(ids.slice(0, 5) as never)).toBeTrue();
        expect(show(ids.slice(0, 6) as never)).toBeFalse();
        expect(show(undefined as never)).toBeFalse();
      });

      it('is not offered when types are mixed or any message is outbound', async () => {
        const c = await shown([
          msg({ receivedAt: 1, topic: 'a' }),
          msg({ receivedAt: 2, topic: 'b', binary: true }),
          msg({ receivedAt: 3, topic: 'c', direction: 'OUTBOUND' }),
          msg({ receivedAt: 4, topic: 'd' })
        ]);
        const byTopic = (...topics: string[]) =>
          c.messages.filter((m: IndexedMessage) => topics.includes(m.topic)).map(m => m.id);
        const show = c.bulkActionControls[0].showIf!;

        expect(show(byTopic('a', 'b') as never)).toBeFalse();
        expect(show(byTopic('a', 'c') as never)).toBeFalse();
        expect(show(byTopic('a', 'd') as never)).toBeTrue();
      });

      it('runs the combined creation on the selected messages', async () => {
        const c = await shown([msg({ receivedAt: 2, topic: 'b' }), msg({ receivedAt: 1, topic: 'a' })]);
        typeChoice({ generateSmartFunctionWithAI: true });

        await c.bulkActionControls[0].callback!(c.messages.map(m => m.id) as never, () => undefined);

        expect(handoff.consume()!.topic).toBe('a');
      });
    });

    it('exposes a single "Create mapping" row action', async () => {
      const c = create();
      typeChoice();

      await c.actionControls[0].callback!({ ...msg({ topic: 'row' }), id: 1, seqNo: 1 } as never, () => undefined);

      expect(handoff.consume()!.topic).toBe('row');
    });
  });
});
