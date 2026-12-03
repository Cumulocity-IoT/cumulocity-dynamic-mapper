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
import { Injectable, inject } from '@angular/core';
import { AlertService, DataGridComponent } from '@c8y/ngx-components';
import { gettext } from '@c8y/ngx-components/gettext';
import { TranslateService } from '@ngx-translate/core';
import { saveAs } from 'file-saver';
import { BehaviorSubject, finalize, take, takeUntil, Subject } from 'rxjs';
import { Direction, Mapping, MappingEnriched } from '../../shared';
import { serializeMappingsForExport } from '../../shared/mapping/util';
import { MappingService } from './mapping.service';
import { ConfirmationModalService } from '../../shared/service/confirmation-modal.service';

/**
 * Service responsible for handling bulk operations on mappings.
 * Extracted from MappingComponent to improve separation of concerns and testability.
 */
@Injectable({
  providedIn: 'root'
})
export class MappingBulkOperationsService {
  private readonly mappingService = inject(MappingService);
  private readonly alertService = inject(AlertService);
  private readonly translateService = inject(TranslateService);
  private readonly confirmationService = inject(ConfirmationModalService);

  /**
   * Activates multiple mappings in bulk
   * @param ids Array of mapping IDs to activate
   * @param mappingsEnriched$ Observable of enriched mappings
   * @param direction The mapping direction (inbound/outbound)
   * @param mappingGrid Reference to the data grid component
   * @param destroy$ Subject for cleanup
   * @param setLoading Callback to set loading state
   */
  activateBulk(
    ids: string[],
    mappingsEnriched$: BehaviorSubject<MappingEnriched[]>,
    direction: Direction,
    mappingGrid: DataGridComponent,
    destroy$: Subject<void>,
    setLoading: (loading: boolean) => void
  ): void {
    this.runBulk(mappingsEnriched$, destroy$, setLoading, async (ms) => {
      try {
        const mappings2Activate = ms
          .filter((m) => ids.includes(m.id))
          .map((me) => me.mapping);

        let successCount = 0;
        const errors: string[] = [];
        for (const mapping of mappings2Activate) {
          try {
            const parameter = { id: mapping.id, active: true };
            await this.mappingService.changeActivationMapping(parameter);
            successCount++;
          } catch (error) {
            errors.push(mapping.name);
          }
        }

        if (errors.length === 0) {
          this.alertService.success(
            this.translateService.instant(gettext('Activated {{successCount}} mapping(s) successfully.'), { successCount })
          );
        } else {
          this.alertService.warning(
            this.translateService.instant(gettext('Activated {{successCount}} mapping(s). Failed for: {{names}}.'), {
              successCount,
              names: errors.join(', ')
            })
          );
        }
        this.mappingService.refreshMappings(direction);
      } catch (error) {
        this.alertService.danger(gettext('Failed to activate mappings'), error);
      }
    });

    mappingGrid.setAllItemsSelected(false);
  }

  /**
   * Deactivates multiple mappings in bulk
   * @param ids Array of mapping IDs to deactivate
   * @param mappingsEnriched$ Observable of enriched mappings
   * @param direction The mapping direction (inbound/outbound)
   * @param mappingGrid Reference to the data grid component
   * @param destroy$ Subject for cleanup
   * @param setLoading Callback to set loading state
   */
  deactivateBulk(
    ids: string[],
    mappingsEnriched$: BehaviorSubject<MappingEnriched[]>,
    direction: Direction,
    mappingGrid: DataGridComponent,
    destroy$: Subject<void>,
    setLoading: (loading: boolean) => void
  ): void {
    this.runBulk(mappingsEnriched$, destroy$, setLoading, async (ms) => {
      try {
        const mappings2Deactivate = ms
          .filter((m) => ids.includes(m.id))
          .map((me) => me.mapping);

        let successCount = 0;
        const errors: string[] = [];
        for (const mapping of mappings2Deactivate) {
          try {
            const parameter = { id: mapping.id, active: false };
            await this.mappingService.changeActivationMapping(parameter);
            successCount++;
          } catch (error) {
            errors.push(mapping.name);
          }
        }

        if (errors.length === 0) {
          this.alertService.success(
            this.translateService.instant(gettext('Deactivated {{successCount}} mapping(s) successfully.'), { successCount })
          );
        } else {
          this.alertService.warning(
            this.translateService.instant(gettext('Deactivated {{successCount}} mapping(s). Failed for: {{names}}.'), {
              successCount,
              names: errors.join(', ')
            })
          );
        }
        this.mappingService.refreshMappings(direction);
      } catch (error) {
        this.alertService.danger(gettext('Failed to deactivate mappings'), error);
      }
    });

    mappingGrid.setAllItemsSelected(false);
  }

  /**
   * Enables or disables debug for multiple mappings in bulk
   */
  debugBulk(
    ids: string[],
    debug: boolean,
    mappingsEnriched$: BehaviorSubject<MappingEnriched[]>,
    direction: Direction,
    mappingGrid: DataGridComponent,
    destroy$: Subject<void>,
    setLoading: (loading: boolean) => void
  ): void {
    this.runBulk(mappingsEnriched$, destroy$, setLoading, async (ms) => {
      try {
        const mappings2Update = ms
          .filter((m) => ids.includes(m.id))
          .map((me) => me.mapping);

        let successCount = 0;
        const errors: string[] = [];
        for (const mapping of mappings2Update) {
          try {
            const parameter = { id: mapping.id, debug };
            await this.mappingService.changeDebuggingMapping(parameter);
            successCount++;
          } catch (error) {
            errors.push(mapping.name);
          }
        }

        if (errors.length === 0) {
          const message = debug
            ? gettext('Enabled debug for {{successCount}} mapping(s) successfully.')
            : gettext('Disabled debug for {{successCount}} mapping(s) successfully.');
          this.alertService.success(this.translateService.instant(message, { successCount }));
        } else {
          const message = debug
            ? gettext('Enabled debug for {{successCount}} mapping(s). Failed for: {{names}}.')
            : gettext('Disabled debug for {{successCount}} mapping(s). Failed for: {{names}}.');
          this.alertService.warning(
            this.translateService.instant(message, { successCount, names: errors.join(', ') })
          );
        }
        this.mappingService.refreshMappings(direction);
      } catch (error) {
        this.alertService.danger(
          debug ? gettext('Failed to enable debug for mappings') : gettext('Failed to disable debug for mappings'),
          error
        );
      }
    });

    mappingGrid.setAllItemsSelected(false);
  }

  /**
   * Exports multiple mappings in bulk
   * @param ids Array of mapping IDs to export
   * @param mappingsEnriched$ Observable of enriched mappings
   * @param direction The mapping direction (inbound/outbound)
   * @param mappingGrid Reference to the data grid component
   * @param destroy$ Subject for cleanup
   * @param setLoading Callback to set loading state
   */
  exportBulk(
    ids: string[],
    mappingsEnriched$: BehaviorSubject<MappingEnriched[]>,
    direction: Direction,
    mappingGrid: DataGridComponent,
    destroy$: Subject<void>,
    setLoading: (loading: boolean) => void
  ): void {
    this.runBulk(mappingsEnriched$, destroy$, setLoading, (ms) => {
      try {
        const mappings2Export = ms
          .filter((m) => ids.includes(m.id))
          .map((me) => me.mapping);

        this.exportMappings(mappings2Export, direction);
      } catch (error) {
        this.alertService.danger(gettext('Failed to export mappings'), error);
      }
    });

    mappingGrid.setAllItemsSelected(false);
  }

  /**
   * Deletes multiple mappings in bulk with confirmation
   * @param ids Array of mapping IDs to delete
   * @param mappingsEnriched$ Observable of enriched mappings
   * @param direction The mapping direction (inbound/outbound)
   * @param mappingGrid Reference to the data grid component
   * @param destroy$ Subject for cleanup
   * @param setLoading Callback to set loading state
   * @param deleteCallback Callback to delete a single mapping
   */
  async deleteBulkWithConfirmation(
    ids: string[],
    mappingsEnriched$: BehaviorSubject<MappingEnriched[]>,
    direction: Direction,
    mappingGrid: DataGridComponent,
    destroy$: Subject<void>,
    setLoading: (loading: boolean) => void
  ): Promise<void> {
    const confirmed = await this.confirmationService.confirmDeletion('mapping', true);
    if (!confirmed) return;

    this.runBulk(mappingsEnriched$, destroy$, setLoading, async (ms) => {
      try {
        const mappings2Delete = ms
          .filter((m) => ids.includes(m.id))
          .map((me) => me.mapping);

        let successCount = 0;
        const errors: string[] = [];
        for (const mapping of mappings2Delete) {
          try {
            await this.mappingService.deleteMapping(mapping.id, direction);
            successCount++;
          } catch (error) {
            errors.push(mapping.name);
          }
        }

        if (errors.length === 0) {
          this.alertService.success(
            this.translateService.instant(gettext('Deleted {{successCount}} mapping(s) successfully.'), { successCount })
          );
        } else {
          this.alertService.warning(
            this.translateService.instant(gettext('Deleted {{successCount}} mapping(s). Failed for: {{names}}.'), {
              successCount,
              names: errors.join(', ')
            })
          );
        }
        // No explicit refreshMappings() here: deleteMapping() above already refreshes the
        // affected direction after each successful delete (the last one leaves the list
        // current), so an extra call here would just be one more wasted refetch.
      } catch (error) {
        this.alertService.danger(gettext('Failed to delete mappings'), error);
      }
    });

    mappingGrid.setAllItemsSelected(false);
  }

  /**
   * Runs one bulk operation against the current mapping list and keeps the loading flag on until the
   * work has actually finished. The flag must not be tied to the observable: take(1) completes as
   * soon as the list is read, which is long before the awaited per-mapping requests are done.
   */
  private runBulk(
    mappingsEnriched$: BehaviorSubject<MappingEnriched[]>,
    destroy$: Subject<void>,
    setLoading: (loading: boolean) => void,
    work: (ms: MappingEnriched[]) => void | Promise<void>
  ): void {
    setLoading(true);
    let started = false;
    mappingsEnriched$
      .pipe(
        take(1),
        takeUntil(destroy$),
        // Safety net only: if the stream is torn down before it emits, the work never starts
        // and nothing else would clear the flag.
        finalize(() => {
          if (!started) {
            setLoading(false);
          }
        })
      )
      .subscribe(async (ms) => {
        started = true;
        try {
          await work(ms);
        } finally {
          setLoading(false);
        }
      });
  }

  /**
   * Exports an array of mappings to a JSON file
   * @param mappings Array of mappings to export
   * @param direction The mapping direction (for filename)
   */
  private exportMappings(mappings: Mapping[], direction: Direction): void {
    const json = serializeMappingsForExport(mappings);
    const blob = new Blob([json]);
    saveAs(blob, `mappings-${direction}.json`);
  }
}
