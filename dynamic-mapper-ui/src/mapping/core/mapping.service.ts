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

import { inject, Injectable } from '@angular/core';
import {
  FetchClient,
  IFetchResponse,
} from '@c8y/client';
import {
  Observable,
  Subject,
  combineLatest,
  map,
  shareReplay,
  switchMap,
  take,
  filter,
  takeUntil,
  catchError,
  distinctUntilChanged,
  debounceTime,
  merge,
  of,
  timeout,
  firstValueFrom
} from 'rxjs';
import { AlertService } from '@c8y/ngx-components';
import { gettext } from '@c8y/ngx-components/gettext';
import { TranslateService } from '@ngx-translate/core';
import {
  BASE_URL,
  Direction,
  SharedService,
  MappingEnriched,
  Operation,
  DeploymentMapEntryDetailed,
  PATH_DEPLOYMENT_EFFECTIVE_ENDPOINT,
  DeploymentMapEntry,
  PATH_DEPLOYMENT_DEFINED_ENDPOINT,
  Mapping,
  MappingVersion,
  MappingVersionCount,
  PATH_MAPPING_ENDPOINT,
  LoggingEventTypeMap,
  LoggingEventType,
  DEPLOYMENT_MAP_FRAGMENT,
  JsonValue,
  Template,
} from '../../shared';

import {
  EventRealtimeService,
  ManagedObjectRealtimeService,
  RealtimeSubjectService
} from '@c8y/ngx-components';
import { buildBackendErrorMessage } from '../../shared/mapping/util';
import { BackendValidationResult, toBackendError } from '../../shared/mapping/mapping-validation-error';

@Injectable({
  providedIn: 'root'
})
export class MappingService {
  // Core dependencies
  private readonly eventRealtimeService: EventRealtimeService;
  private readonly managedObjectRealtimeService: ManagedObjectRealtimeService;

  // Observables and subjects
  private readonly updateMappingEnriched$ = new Subject<MappingEnriched>();
  private unsubscribe$ = new Subject<void>();

  mappingsOutboundEnriched$: Observable<MappingEnriched[]>;
  mappingsInboundEnriched$: Observable<MappingEnriched[]>;

  // Cache
  private _agentId: string;
  private readonly JSONATA = require('jsonata');
  deprecationModalShown = false;
  private readonly versionsCache = new Map<string, MappingVersion[]>();

  private readonly alertService = inject(AlertService);
  private readonly translateService = inject(TranslateService);

  constructor(
    private readonly sharedService: SharedService,
    private readonly client: FetchClient
  ) {
    const realtimeSubjectService = inject(RealtimeSubjectService);
    this.eventRealtimeService = new EventRealtimeService(realtimeSubjectService);
    this.managedObjectRealtimeService = new ManagedObjectRealtimeService(realtimeSubjectService);
    this.initializeMappingsEnriched();
  }

  // TODO ngOnDestroy is not called for services, find alternative how to stop the realtime service
  ngOnDestroy(): void {
    this.unsubscribe$.next();
    this.unsubscribe$.complete();
    this.eventRealtimeService?.stop();
    this.managedObjectRealtimeService?.stop();
  }

  // ===== MAPPING OPERATIONS =====

  async changeActivationMapping(parameter: Record<string, string | boolean>): Promise<IFetchResponse> {
    return await this.sharedService.runOperation({
      operation: Operation.ACTIVATE_MAPPING,
      parameter
    });
  }

  async addSampleMappings(parameter: Record<string, string | boolean>): Promise<IFetchResponse> {
    return await this.sharedService.runOperation({
      operation: Operation.ADD_SAMPLE_MAPPINGS,
      parameter
    });
  }

  listenToUpdateMapping(): Observable<MappingEnriched> {
    return this.updateMappingEnriched$;
  }

  initiateUpdateMapping(mapping: MappingEnriched): void {
    this.updateMappingEnriched$.next(mapping);
  }

  async changeDebuggingMapping(parameter: Record<string, string | boolean>): Promise<IFetchResponse> {
    return await this.sharedService.runOperation({
      operation: Operation.DEBUG_MAPPING,
      parameter
    });
  }

  resetCache(): void {
    // Implementation as needed
  }

  // ===== MAPPING CRUD OPERATIONS =====

  async getMapping(id: string): Promise<Mapping> {
    const response = await this.client.fetch(
      `${BASE_URL}/${PATH_MAPPING_ENDPOINT}/${id}`,
      { headers: { 'content-type': 'application/json' }, method: 'GET' }
    );
    if (!response.ok) throw new Error(response.statusText);
    return response.json();
  }

  async getMappings(direction: Direction): Promise<Mapping[]> {
    const path = direction ? `${BASE_URL}/${PATH_MAPPING_ENDPOINT}?direction=${direction}` : `${BASE_URL}/${PATH_MAPPING_ENDPOINT}`;
    const response = await this.client.fetch(path,
      {
        headers: {
          'content-type': 'application/json'
        },
        method: 'GET'
      }
    );
    if (!response.ok) throw new Error(response.statusText);
    const result: Mapping[] = await response.json();
    return result;
  }

  /**
   * @param direction when known, refreshes only that direction's mapping list instead of both —
   * callers that only have the mapping `id` (not the full {@link Mapping}) can omit it, at the
   * cost of an extra redundant refetch of the other, untouched direction.
   */
  async deleteMapping(id: string, direction?: Direction): Promise<string> {
    const response = await this.client.fetch(
      `${BASE_URL}/${PATH_MAPPING_ENDPOINT}/${id}`,
      {
        headers: {
          'content-type': 'application/json'
        },
        method: 'DELETE'
      }
    );
    if (!response.ok) throw new Error(response.statusText);
    this.refreshAfterMutation(direction);
    return response.text();
  }

  /**
   * Asks the server whether it would accept the mapping, without saving it. The same rules as a save,
   * including those only the backend knows (expression syntax, empty paths, retired types, ...).
   */
  async validateMapping(mapping: Mapping): Promise<BackendValidationResult> {
    const response = await this.client.fetch(`${BASE_URL}/${PATH_MAPPING_ENDPOINT}/validate`, {
      headers: {
        'content-type': 'application/json'
      },
      body: JSON.stringify(mapping),
      method: 'POST'
    });
    if (!response.ok) {
      const error = await response.json().catch(() => ({}));
      throw new Error(buildBackendErrorMessage(error, this.translateService.instant(gettext('Could not validate mapping')), (t) => this.translateService.instant(t)));
    }
    return response.json();
  }

  async createMapping(mapping: Mapping): Promise<Mapping> {
    const response = await this.client.fetch(`${BASE_URL}/${PATH_MAPPING_ENDPOINT}`, {
      headers: {
        'content-type': 'application/json'
      },
      body: JSON.stringify(mapping),
      method: 'POST'
    });
    if (!response.ok) {
      const error = await response.json().catch(() => ({}));
      throw toBackendError(error, buildBackendErrorMessage(error, this.translateService.instant(gettext('Could not create mapping')), (t) => this.translateService.instant(t)));
    }
    const m = await response.json();
    this.refreshAfterMutation(mapping.direction);
    return m;
  }

  /**
   * Refreshes just the given direction's mapping list, or both when the direction is unknown to
   * the caller. Consolidated here so a create/update/delete doesn't unconditionally refetch the
   * untouched direction too (doubling API calls) whenever the caller does know which one changed.
   */
  private refreshAfterMutation(direction?: Direction): void {
    this.sharedService.reloadMappings(direction);
  }

  // ===== VERSION & DRAFT OPERATIONS =====

  /**
   * Returns the unpublished draft (working copy) for a mapping line, or null when
   * there is no draft (HTTP 204).
   */
  async getDraft(id: string): Promise<Mapping | null> {
    const response = await this.client.fetch(
      `${BASE_URL}/${PATH_MAPPING_ENDPOINT}/${id}/draft`,
      { headers: { 'content-type': 'application/json' }, method: 'GET' }
    );
    if (response.status === 204) return null;
    if (!response.ok) throw new Error(response.statusText);
    return response.json();
  }

  /**
   * Saves edits into the mapping line's draft without changing the running/active
   * configuration. Throws on a 409 (the draft was modified concurrently).
   */
  async saveDraft(id: string, mapping: Mapping): Promise<Mapping> {
    const response = await this.client.fetch(
      `${BASE_URL}/${PATH_MAPPING_ENDPOINT}/${id}/draft`,
      {
        headers: { 'content-type': 'application/json' },
        body: JSON.stringify(mapping),
        method: 'PUT'
      }
    );
    if (response.status === 409) {
      throw new Error('The draft was modified concurrently. Please reload before saving.');
    }
    if (!response.ok) {
      const error = await response.json().catch(() => ({}));
      throw toBackendError(error, buildBackendErrorMessage(error, response.statusText, (t) => this.translateService.instant(t)));
    }
    return response.json();
  }

  /** Discards the mapping line's current draft. No-op when there is no draft. */
  async deleteDraft(id: string): Promise<void> {
    const response = await this.client.fetch(
      `${BASE_URL}/${PATH_MAPPING_ENDPOINT}/${id}/draft`,
      { method: 'DELETE' }
    );
    if (!response.ok && response.status !== 204) {
      const error = await response.json().catch(() => ({}));
      throw new Error(error.message ?? response.statusText);
    }
  }

  /**
   * Publishes the mapping line's current draft as a new immutable version. Does not
   * activate it.
   */
  async publishDraft(id: string, version: string, note?: string): Promise<MappingVersion> {
    const params = new URLSearchParams({ version });
    if (note) params.set('note', note);
    const response = await this.client.fetch(
      `${BASE_URL}/${PATH_MAPPING_ENDPOINT}/${id}/publish?${params}`,
      { headers: { 'content-type': 'application/json' }, method: 'POST' }
    );
    if (!response.ok) {
      const error = await response.json().catch(() => ({}));
      throw toBackendError(error, buildBackendErrorMessage(error, response.statusText, (t) => this.translateService.instant(t)));
    }
    const mv = await response.json();
    this.clearVersionsCache(id);
    return mv;
  }

  /** Returns suggested semver bumps (patch / minor / major) based on the highest published version. */
  async suggestNextVersions(id: string): Promise<{ patch: string; minor: string; major: string }> {
    const response = await this.client.fetch(
      `${BASE_URL}/${PATH_MAPPING_ENDPOINT}/${id}/version/suggest`,
      { headers: { 'content-type': 'application/json' }, method: 'GET' }
    );
    if (!response.ok) throw new Error(response.statusText);
    return response.json();
  }

  /** Returns the published version count for every mapping matching the direction in one backend call. */
  async getVersionCounts(direction?: Direction): Promise<MappingVersionCount[]> {
    const query = direction ? `?direction=${direction}` : '';
    const response = await this.client.fetch(
      `${BASE_URL}/${PATH_MAPPING_ENDPOINT}/version-counts${query}`,
      { headers: { 'content-type': 'application/json' }, method: 'GET' }
    );
    if (!response.ok) throw new Error(response.statusText);
    return response.json();
  }

  /** Lists all published versions of a mapping line. Results are cached until clearVersionsCache() is called. */
  async getVersions(id: string): Promise<MappingVersion[]> {
    if (this.versionsCache.has(id)) {
      return this.versionsCache.get(id)!;
    }
    const response = await this.client.fetch(
      `${BASE_URL}/${PATH_MAPPING_ENDPOINT}/${id}/version`,
      { headers: { 'content-type': 'application/json' }, method: 'GET' }
    );
    if (!response.ok) throw new Error(response.statusText);
    const versions: MappingVersion[] = await response.json();
    this.versionsCache.set(id, versions);
    return versions;
  }

  /** Clears the versions cache. Pass an id to evict a single mapping; omit to clear all. */
  clearVersionsCache(id?: string): void {
    if (id) {
      this.versionsCache.delete(id);
    } else {
      this.versionsCache.clear();
    }
  }

  /** Returns a single published version of a mapping line. */
  async getVersion(id: string, version: string): Promise<MappingVersion> {
    const response = await this.client.fetch(
      `${BASE_URL}/${PATH_MAPPING_ENDPOINT}/${id}/version/${encodeURIComponent(version)}`,
      { headers: { 'content-type': 'application/json' }, method: 'GET' }
    );
    if (!response.ok) throw new Error(response.statusText);
    return response.json();
  }

  /** Updates the change note of a published version (the only mutable field). */
  async updateVersionNote(id: string, version: string, note: string): Promise<MappingVersion> {
    const response = await this.client.fetch(
      `${BASE_URL}/${PATH_MAPPING_ENDPOINT}/${id}/version/${encodeURIComponent(version)}?note=${encodeURIComponent(note ?? '')}`,
      { headers: { 'content-type': 'application/json' }, method: 'PATCH' }
    );
    if (!response.ok) throw new Error(response.statusText);
    const mv = await response.json();
    this.clearVersionsCache(id);
    return mv;
  }

  /** Deletes an inactive published version. The active version cannot be deleted. */
  async deleteVersion(id: string, version: string): Promise<void> {
    const response = await this.client.fetch(
      `${BASE_URL}/${PATH_MAPPING_ENDPOINT}/${id}/version/${encodeURIComponent(version)}`,
      { headers: { 'content-type': 'application/json' }, method: 'DELETE' }
    );
    if (!response.ok) {
      const error = await response.json().catch(() => ({}));
      throw new Error(error.message ?? response.statusText);
    }
    this.clearVersionsCache(id);
  }

  /**
   * Activates a specific version of a mapping line (rollback / roll-forward). The
   * backend swaps the version's snapshot into the runnable mapping (single active
   * version, C-1).
   */
  async activateVersion(id: string, version: string): Promise<IFetchResponse> {
    const response = await this.changeActivationMapping({ id, active: true, version });
    // runOperation resolves for any HTTP status; without this a failed activation (unknown
    // version, validation, connector subscription failure) was reported to the user as success.
    if (!response.ok) {
      const error = await response.json().catch(() => ({}));
      const failedConnectors = response.status === 400 && error && !error.message
        ? Object.values(error).join(', ')
        : '';
      throw new Error(
        failedConnectors
          ? `Could not update subscriptions on connector(s): ${failedConnectors}`
          : (error?.message ?? response.statusText)
      );
    }
    this.clearVersionsCache(id);
    return response;
  }

  // ===== DEPLOYMENT OPERATIONS =====

  async getEffectiveDeploymentMap(): Promise<
    Record<string, DeploymentMapEntryDetailed>
  > {
    const response = await this.client.fetch(
      `${BASE_URL}/${PATH_DEPLOYMENT_EFFECTIVE_ENDPOINT}`,
      {
        headers: {
          'content-type': 'application/json'
        },
        method: 'GET'
      }
    );
    if (!response.ok) throw new Error(await this.extractErrorMessage(response));
    // Backend returns a map keyed by mapping identifier, not an array.
    const mappings: Record<string, DeploymentMapEntryDetailed> =
      await response.json();
    return mappings;
  }

  async getDefinedDeploymentMapEntry(
    mappingIdent: string
  ): Promise<DeploymentMapEntry> {
    const response = await this.client.fetch(
      `${BASE_URL}/${PATH_DEPLOYMENT_DEFINED_ENDPOINT}/${mappingIdent}`,
      {
        headers: {
          'content-type': 'application/json'
        },
        method: 'GET'
      }
    );
    if (!response.ok) throw new Error(await this.extractErrorMessage(response));
    const mapEntry: string[] = await response.json();
    const result: DeploymentMapEntry = {
      identifier: mappingIdent,
      connectors: mapEntry
    };
    return result;
  }

  async updateDefinedDeploymentMapEntry(
    entry: DeploymentMapEntry
  ): Promise<string> {
    const response = await this.client.fetch(
      `${BASE_URL}/${PATH_DEPLOYMENT_DEFINED_ENDPOINT}/${entry.identifier}`,
      {
        headers: {
          'content-type': 'application/json'
        },
        body: JSON.stringify(entry.connectors ?? []),
        method: 'PUT'
      }
    );
    // The backend validates connector identifiers (400 on unknown/stale connectors)
    // and reconciles subscriptions live, so surface its message rather than a bare status text.
    if (!response.ok) throw new Error(await this.extractErrorMessage(response));
    return response.text();
  }

  /**
   * Extracts a human-readable error message from a failed response. The backend returns a
   * Spring error body with a `message` field (e.g. "Unknown connector identifier(s): [...]");
   * fall back to the status text when the body is empty or not JSON.
   */
  private async extractErrorMessage(response: Response): Promise<string> {
    try {
      const body = await response.json();
      if (body?.message) return body.message;
    } catch {
      // body was not JSON; fall through to status text
    }
    return response.statusText || `Request failed (${response.status})`;
  }


  // ===== UTILITY METHODS =====

  /**
   * Compiles an expression for the editor's live evaluation. The backend provides `$isDuplicate(key, windowSeconds)`
   * in the execution filter only. It needs the message history, which the browser does not have, so with
   * `allowDeduplication` the editor reports "no duplicate". Without it the editor would mark every filter that uses it
   * as invalid and block saving. Every other expression (inventory filter, substitutions) does not get the stub, so
   * the editor rejects `$isDuplicate` there as the backend does at runtime.
   */
  private compileExpression(path: string, allowDeduplication: boolean) {
    const expression = this.JSONATA(path);
    if (allowDeduplication) {
      expression.registerFunction('isDuplicate', () => false);
      expression.registerFunction('isWillMessage', () => false);
    }
    return expression;
  }

  /** @param allowDeduplication true only for the execution filter, the one expression where `$isDuplicate` works */
  async evaluateExpression(
    json: Template | undefined,
    path: string,
    allowDeduplication = false
  ): Promise<JsonValue> {
    let result: JsonValue = '';
    if (path != undefined && path != '' && json != undefined) {
      const expression = this.compileExpression(path, allowDeduplication);
      result = expression.evaluate(json) as JsonValue;
    }
    return result;
  }

  async validateExpression(json: JSON, path: string, allowDeduplication = false): Promise<boolean> {
    let result = true;
    if (path != undefined && path != '' && json != undefined) {
      const expression = this.compileExpression(path, allowDeduplication);
      try {
        expression.evaluate(json) as JSON;
      } catch (error) {
        return false;
      }
    }
    return result;
  }


  refreshMappings(direction: Direction) {
    this.sharedService.reloadMappings(direction === Direction.INBOUND ? Direction.INBOUND : Direction.OUTBOUND);
  }

  /**
   * Like {@link refreshMappings}, but resolves once the reloaded list has arrived. Callers that
   * navigate to the grid right after changing a mapping await it so the grid never renders the
   * previous, cached state (an outdated version or "draft" badge) before the reload lands.
   * Gives up after a few seconds: the grid reloads on its own, so a slow backend must not hold up
   * navigation.
   */
  async reloadMappings(direction: Direction): Promise<void> {
    // The stream is shareReplay(1): a cached value, if there is one, is replayed synchronously during
    // subscribe. Ignore everything up to the moment the reload is triggered and take the first
    // emission after it. Counting emissions instead (skip(1)) would swallow the real reload result
    // whenever no cached value exists yet, and then wait out the timeout.
    let reloadTriggered = false;
    const fresh = firstValueFrom(
      this.getMappingsObservable(direction).pipe(
        filter(() => reloadTriggered),
        take(1),
        timeout({ first: 5000, with: () => of(null) })
      ),
      { defaultValue: null }
    );
    reloadTriggered = true;
    this.refreshMappings(direction);
    await fresh;
  }

  getMappingsObservable(direction: Direction): Observable<MappingEnriched[]> {
    if (direction == Direction.INBOUND) {
      return this.mappingsInboundEnriched$;
    } else {
      return this.mappingsOutboundEnriched$;
    }
  }

  // ===== PRIVATE METHODS =====

  private initializeMappingsEnriched(): void {
    this.mappingsInboundEnriched$ = this.sharedService.reloadInbound$.pipe(
      switchMap(() => this.loadMappingsEnriched(Direction.INBOUND)),
      shareReplay(1)
    );

    this.mappingsOutboundEnriched$ = this.sharedService.reloadOutbound$.pipe(
      switchMap(() => this.loadMappingsEnriched(Direction.OUTBOUND)),
      shareReplay(1)
    );

    // Initialize subscriptions. No error callback needed: loadMappingsEnriched() never lets an
    // error reach this subscription (see its own catchError) — without that, a single transient
    // fetch failure would permanently cache an error in the shareReplay(1) buffer above, and
    // every later reloadMappings() (Refresh button, CRUD ops, bulk actions,
    // a freshly (re)created MappingComponent) would silently become a no-op forever.
    this.mappingsInboundEnriched$.pipe(take(1)).subscribe();
    this.mappingsOutboundEnriched$.pipe(take(1)).subscribe();
    this.sharedService.reloadMappings();
  }

  private loadMappingsEnriched(direction: Direction): Observable<MappingEnriched[]> {
    return combineLatest([
      this.getMappings(direction),
      this.getEffectiveDeploymentMap()
    ]).pipe(
      map(([mappings, mappingsDeployed]) =>
        (mappings ?? []).map(mapping => ({
          id: mapping.id,
          mapping,
          connectors: mappingsDeployed[mapping.identifier]?.connectors
        }))
      ),
      catchError(error => {
        console.error(`Failed to load ${direction} mappings:`, error);
        this.alertService.danger(
          this.translateService.instant(
            direction === Direction.INBOUND
              ? gettext('Failed to load inbound mappings.')
              : gettext('Failed to load outbound mappings.')
          )
        );
        return of([]);
      })
    );
  }

  get realtimeActive(): boolean {
    return this.eventRealtimeService.active;
  }

  /** Pauses/resumes live updates without tearing down the subscriptions; resuming catches up. */
  setRealtimeActive(active: boolean): void {
    if (active === this.realtimeActive) return;
    if (active) {
      this.eventRealtimeService.start();
      this.managedObjectRealtimeService.start();
      this.sharedService.reloadMappings();
    } else {
      this.eventRealtimeService.stop();
      this.managedObjectRealtimeService.stop();
    }
  }

  async stopChangedMappingEvents() {
    if (this.eventRealtimeService) {
      this.eventRealtimeService.stop();
      this.managedObjectRealtimeService.stop();
      this.unsubscribe$.next();
      this.unsubscribe$.complete();
      this.unsubscribe$ = new Subject<void>();
    }
  }

  async startChangedMappingEvents(): Promise<void> {
    if (!this._agentId) {
      this._agentId = await this.sharedService.getDynamicMappingServiceAgent();
    }

    this.eventRealtimeService.start();
    this.managedObjectRealtimeService.start();

    const mappingChanged$ = this.eventRealtimeService
      .onAll$(this._agentId)
      .pipe(
        map((p) => p['data']),
        filter(
          (payload) =>
            payload['type'] ==
            LoggingEventTypeMap[LoggingEventType.MAPPING_CHANGED_EVENT_TYPE].type
        )
      );

    // The effective deployment map is derived in the backend from the d11r_deploymentMap
    // fragment of the agent managed object, so a change there means every mapping's deployed
    // connectors may have changed. Every agent update (e.g. mapping statistics) can carry the
    // whole fragment, hence compare before reloading.
    const deploymentChanged$ = this.managedObjectRealtimeService
      .onAll$(this._agentId)
      .pipe(
        map((update) => update?.data?.[DEPLOYMENT_MAP_FRAGMENT]),
        filter((deploymentMap) => deploymentMap !== undefined),
        map((deploymentMap) => JSON.stringify(deploymentMap)),
        distinctUntilChanged()
      );

    // Pushes sent while the realtime connection was down are lost, so re-sync on reconnect.
    const reconnected$ = this.eventRealtimeService.reconnect$;

    merge(mappingChanged$, deploymentChanged$, reconnected$)
      .pipe(debounceTime(200), takeUntil(this.unsubscribe$))
      .subscribe(() => {
        this.sharedService.reloadMappings();
      });
  }
}
