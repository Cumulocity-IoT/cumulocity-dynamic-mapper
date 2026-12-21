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
import { Component, inject, OnDestroy, OnInit, ViewEncapsulation, ChangeDetectionStrategy } from '@angular/core';
import {
  ActionControl,
  AlertService,
  Column,
  ColumnDataType,
  CommonModule,
  CoreModule,
  Pagination,
  PopoverConfirmComponent,
  DatePipe
} from '@c8y/ngx-components';
import { confirmWithPopover } from '../../shared/component/popover-confirm';
import { BehaviorSubject, catchError, EMPTY, map, Subject, takeUntil } from 'rxjs';
import {
  Direction,
  Feature,
  MAPPING_STATUS_UNSPECIFIED,
  MAPPING_STATUS_UNSPECIFIED_LABEL,
  MappingStatus,
  Operation,
  SharedService
} from '../../shared';
import { MonitoringService } from '../shared/monitoring.service';
import { NumberRendererComponent } from '../../shared/component/renderer/number.renderer.component';
import { NameRendererComponent } from '../../shared/component/renderer/name.renderer.component';
import { ExpandableTextRendererComponent } from '../../shared/component/renderer/expandable-text.renderer.component';
import { ActivatedRoute, Router } from '@angular/router';
import { gettext } from '@c8y/ngx-components/gettext';

interface MonitoringComponentState {
  mappingStatuses: MappingStatus[];
  isLoading: boolean;
  error: string | null;
}
import { provideGridPersistence } from '../../shared/misc/grid-persistence';
import { TranslateService } from '@ngx-translate/core';

@Component({
  selector: 'd11r-mapping-monitoring-grid',
  templateUrl: 'monitoring.component.html',
  styleUrls: ['../../shared/mapping/mapping.style.css'],
  encapsulation: ViewEncapsulation.None,
  changeDetection: ChangeDetectionStrategy.OnPush,
  standalone: true,
  providers: [...provideGridPersistence('monitoring-statistic-v2'), DatePipe],
  imports: [CoreModule, CommonModule]
})
export class MonitoringComponent implements OnInit, OnDestroy {
  // Modern Angular dependency injection
  private readonly router = inject(Router);
  private readonly translateService = inject(TranslateService);
  /** c8yDate: formats by the user's date preferences, unlike Date#toLocaleString (browser locale). */
  private readonly datePipe = inject(DatePipe);
  private readonly monitoringService = inject(MonitoringService);
  private readonly alertService = inject(AlertService);
  private readonly sharedService = inject(SharedService);
  private readonly route = inject(ActivatedRoute);

  // Subscription management
  private readonly destroy$ = new Subject<void>();

  // State management
  readonly state$ = new BehaviorSubject<MonitoringComponentState>({
    mappingStatuses: [],
    isLoading: false,
    error: null
  });


  readonly mappingStatus$ = this.state$.pipe(
    map(state => state.mappingStatuses),
    // Keep the catch-all "Unmapped messages" row (direction is null because it spans both
    // directions): it counts messages that matched no mapping and errors raised before any
    // mapping could be resolved. Filtering strictly by direction hid it from both tabs, so
    // those messages were counted server-side and never shown anywhere.
    map(statuses => statuses.filter(st => st.direction === this.direction || !st.direction)),
    map(statuses => this.sortWithUnmappedLast(statuses)),
    map(statuses => statuses.map(st => this.withDisplayFields(st))))
  readonly isLoading$ = this.state$.pipe(map(state => state.isLoading));
  readonly error$ = this.state$.pipe(map(state => state.error));

  /**
   * Left to right: what the row is (name, topic), whether it is healthy (status), what happened to the messages
   * (received, then the four outcomes), and when (last message, last error). The widths fit the headers in full
   * and leave the free space to the name and the topic. The last error is kept to one line with a "More" button,
   * so a long error text does not stretch its row.
   */
  private readonly baseColumns: Column[] = [
    {
      name: 'name',
      header: gettext('Name'),
      path: 'name',
      filterable: false,
      // No sortOrder: the grid would then re-sort the rows alphabetically and drop the
      // catch-all row into the middle of the list. Ordering is done in sortWithUnmappedLast()
      // instead, which keeps that row pinned to the end; the header stays clickable for users
      // who want a different order.
      sortable: true,
      dataType: ColumnDataType.TextShort,
      cellRendererComponent: NameRendererComponent,
      visible: true,
      gridTrackSize: 'minmax(200px, 1.6fr)'
    },
    {
      name: 'mappingTopic',
      header: gettext('Mapping topic'),
      path: 'mappingTopic',
      filterable: false,
      sortable: true,
      dataType: ColumnDataType.TextShort,
      gridTrackSize: 'minmax(120px, 1fr)'
    },
    {
      name: 'publishTopic',
      header: gettext('Publish topic'),
      path: 'publishTopic',
      filterable: false,
      sortable: true,
      dataType: ColumnDataType.TextShort,
      gridTrackSize: 'minmax(120px, 1fr)'
    },
    {
      header: gettext('Status'),
      name: 'healthDisplay',
      path: 'healthDisplay',
      filterable: false,
      sortable: false,
      dataType: ColumnDataType.TextShort,
      gridTrackSize: '170px'
    },
    {
      header: gettext('Received'),
      name: 'messagesReceived',
      path: 'messagesReceived',
      filterable: true,
      sortable: true,
      cellRendererComponent: NumberRendererComponent,
      dataType: ColumnDataType.Numeric,
      gridTrackSize: '110px'
    },
    {
      header: gettext('Processed'),
      name: 'messagesProcessed',
      path: 'messagesProcessed',
      filterable: true,
      sortable: true,
      cellRendererComponent: NumberRendererComponent,
      dataType: ColumnDataType.Numeric,
      gridTrackSize: '115px'
    },
    {
      header: gettext('Filtered'),
      name: 'messagesFiltered',
      path: 'messagesFiltered',
      filterable: true,
      sortable: true,
      cellRendererComponent: NumberRendererComponent,
      dataType: ColumnDataType.Numeric,
      gridTrackSize: '105px'
    },
    {
      header: gettext('Repeated'),
      name: 'messagesDuplicate',
      path: 'messagesDuplicate',
      filterable: true,
      sortable: true,
      cellRendererComponent: NumberRendererComponent,
      dataType: ColumnDataType.Numeric,
      gridTrackSize: '110px'
    },
    {
      header: gettext('Errors'),
      name: 'errors',
      path: 'errors',
      filterable: true,
      sortable: true,
      cellRendererComponent: NumberRendererComponent,
      dataType: ColumnDataType.Numeric,
      gridTrackSize: '95px'
    },
    {
      header: gettext('Error rate'),
      name: 'errorRateDisplay',
      path: 'errorRateDisplay',
      filterable: false,
      sortable: false,
      dataType: ColumnDataType.TextShort,
      gridTrackSize: '110px',
      visible: false
    },
    {
      header: gettext('Requests (failed)'),
      name: 'requestsDisplay',
      path: 'requestsDisplay',
      filterable: false,
      sortable: false,
      dataType: ColumnDataType.TextShort,
      gridTrackSize: '150px',
      visible: false
    },
    {
      header: gettext('Time avg / max'),
      name: 'processingTimeDisplay',
      path: 'processingTimeDisplay',
      filterable: false,
      sortable: false,
      dataType: ColumnDataType.TextShort,
      gridTrackSize: '140px',
      visible: false
    },
    {
      header: gettext('Last message'),
      name: 'lastMessageDisplay',
      path: 'lastMessageDisplay',
      filterable: false,
      sortable: false,
      dataType: ColumnDataType.TextShort,
      gridTrackSize: '200px'
    },
    {
      header: gettext('Last error'),
      name: 'lastErrorDisplay',
      path: 'lastErrorDisplay',
      filterable: false,
      sortable: false,
      dataType: ColumnDataType.TextShort,
      cellRendererComponent: ExpandableTextRendererComponent,
      gridTrackSize: 'minmax(220px, 2fr)'
    }
  ] as const;

  columns: Column[] = [];

  readonly pagination: Pagination = {
    pageSize: 5,
    currentPage: 1
  };

  feature: Feature;
  actionControls: ActionControl[] = [];
  titleStatistic: string;
  direction: Direction;


  async ngOnInit(): Promise<void> {
    try {
      this.updateState({ isLoading: true, error: null });

      this.initializeDirection();
      this.feature = this.route.snapshot.data['feature'];
      this.initializeColumns();

      await this.initializeMonitoringService();

      this.updateState({ isLoading: false });
    } catch (error) {
      this.handleError('Failed to initialize monitoring', error);
    }
  }

  ngOnDestroy(): void {
    this.destroy$.next();
    this.destroy$.complete();
    this.monitoringService.stopMonitoring();
  }

  async refreshStatisticsMapping(): Promise<void> {
    try {
      this.updateState({ isLoading: true, error: null });

      await this.sharedService.runOperation({
        operation: Operation.REFRESH_STATUS_MAPPING
      });

      // this.alertService.success(
      //   gettext('Mapping status refreshed successfully.')
      // );
    } catch (error) {
      this.handleError('Failed to refresh mapping status', error);
    } finally {
      this.updateState({ isLoading: false });
    }
  }

  async resetStatisticsMapping(popover: PopoverConfirmComponent): Promise<void> {
    const confirmed = await confirmWithPopover(popover, {
      title: gettext('Reset mapping statistic'),
      message: gettext('You are about to delete the mapping statistic. Do you want to proceed?'),
      okLabel: gettext('Delete')
    });
    if (confirmed) {
      await this.performReset();
    }
  }

  /**
   * Mappings by name, with the catch-all "Unmapped messages" row always last: it is not a
   * mapping, it is the bucket for everything no mapping claimed, so it belongs at the bottom
   * rather than wherever its label happens to fall alphabetically.
   */
  private sortWithUnmappedLast(statuses: MappingStatus[]): MappingStatus[] {
    return [...(statuses ?? [])].sort((a, b) => {
      const aUnmapped = a.identifier === MAPPING_STATUS_UNSPECIFIED;
      const bUnmapped = b.identifier === MAPPING_STATUS_UNSPECIFIED;
      if (aUnmapped !== bUnmapped) {
        return aUnmapped ? 1 : -1;
      }
      return this.displayName(a).localeCompare(this.displayName(b), undefined, { sensitivity: 'base' });
    });
  }

  /**
   * Adds read-only display strings for the timestamp / last-error columns. Epoch 0 (or absent,
   * from an older backend) means "never", shown as an empty cell rather than 1970.
   */
  private withDisplayFields(status: MappingStatus): MappingStatus & {
    lastMessageDisplay: string;
    lastErrorDisplay: string;
    errorRateDisplay: string;
    healthDisplay: string;
    requestsDisplay: string;
    processingTimeDisplay: string;
  } {
    const when = (ms?: number) => (ms ? (this.datePipe.transform(ms, 'medium') ?? '') : '');
    const received = status.messagesReceived ?? 0;
    const errors = status.errors ?? 0;
    // errors can exceed received (the catch-all row counts failures raised before a message
    // reaches any mapping), so cap the rate rather than show 250%.
    const rate = received > 0 ? Math.min(100, (errors / received) * 100) : null;
    const streak = status.currentFailureCount ?? 0;
    const timed = status.timedMessages ?? 0;
    const created = status.requestsCreated ?? 0;
    return {
      ...status,
      // Empty rather than 0 when nothing was measured: a mapping that never ran has no latency.
      requestsDisplay: timed > 0 ? `${created} (${status.requestsFailed ?? 0})` : '',
      processingTimeDisplay: timed > 0
        ? `${Math.round((status.processingTimeTotalMs ?? 0) / timed)} / ${status.processingTimeMaxMs ?? 0} ms`
        : '',
      errorRateDisplay: rate === null ? '' : `${rate < 10 && rate > 0 ? rate.toFixed(1) : Math.round(rate)}%`,
      // The consecutive-failure streak, not the lifetime error count: it says whether the
      // mapping is broken *now*, which a lifetime rate cannot (one old burst keeps it high).
      healthDisplay: streak > 0 ? `Failing (${streak} in a row)` : received > 0 ? 'OK' : 'Idle',
      lastMessageDisplay: when(status.lastMessageAt),
      lastErrorDisplay: status.lastError
        ? `${when(status.lastErrorAt)} - ${status.lastError}`
        : ''
    };
  }

  /** Mirrors NameRendererComponent: sort by what the user actually reads. */
  private displayName(status: MappingStatus): string {
    return status.identifier === MAPPING_STATUS_UNSPECIFIED
      ? MAPPING_STATUS_UNSPECIFIED_LABEL
      : status.name ?? '';
  }

  private initializeDirection(): void {
    const href = this.router.url;
    this.direction = href.includes('/monitoring/statistic/inbound')
      ? Direction.INBOUND
      : Direction.OUTBOUND;
    this.titleStatistic = `Statistic ${this.direction.toLowerCase()}`;
  }

  private initializeColumns(): void {
    this.columns = this.baseColumns.filter(column => {
      if (this.direction === Direction.INBOUND && column.name === 'publishTopic') {
        return false;
      }
      if (this.direction === Direction.OUTBOUND && column.name === 'mappingTopic') {
        return false;
      }
      return true;
    });
  }

  private async initializeMonitoringService(): Promise<void> {
    await this.monitoringService.startMonitoring();

    this.monitoringService
      .getMappingStatus()
      .pipe(
        takeUntil(this.destroy$),
        catchError(error => {
          this.handleError('Failed to get mapping status', error);
          // Empty the table, but end the stream without emitting: an emission would reach the subscriber,
          // whose `error: null` wipes the message handleError() just stored (only the toast would remain).
          this.updateState({ mappingStatuses: [] });
          return EMPTY;
        })
      )
      .subscribe(statuses => {
        this.updateState({
          mappingStatuses: statuses,
          error: null
        });
      });
  }
  private async performReset(): Promise<void> {
    try {
      this.updateState({ isLoading: true });

      const resetResponse = await this.sharedService.runOperation({
        operation: Operation.RESET_STATISTICS_MAPPING
      });

      if (resetResponse.status < 200 || resetResponse.status >= 300) {
        throw new Error(`Reset failed with status: ${resetResponse.status}`);
      }

      const refreshResponse = await this.sharedService.runOperation({
        operation: Operation.REFRESH_STATUS_MAPPING
      });

      if (refreshResponse.status < 200 || refreshResponse.status >= 300) {
        throw new Error(`Refresh after reset failed with status: ${refreshResponse.status}`);
      }

      this.alertService.success(gettext('Mapping statistic reset successfully.'));
    } catch (error) {
      this.handleError('Failed to reset mapping statistic', error);
    } finally {
      this.updateState({ isLoading: false });
    }
  }


  private updateState(partialState: Partial<MonitoringComponentState>): void {
    const currentState = this.state$.value;
    this.state$.next({ ...currentState, ...partialState });
  }

  private handleError(message: string, error: unknown): void {
    console.error(message, error);

    const errorMessage = error instanceof Error
      ? error.message
      : this.translateService.instant(gettext('Unknown error occurred'));

    this.updateState({
      error: errorMessage,
      isLoading: false
    });

    this.alertService.danger(gettext(message));
  }

}