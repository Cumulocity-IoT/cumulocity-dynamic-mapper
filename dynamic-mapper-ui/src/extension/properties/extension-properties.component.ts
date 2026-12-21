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
import { Component, OnInit, ChangeDetectionStrategy } from '@angular/core';
import { ActivatedRoute } from '@angular/router';
import { IManagedObject } from '@c8y/client';
import * as jsYaml from 'js-yaml';

import { CoreModule, PropertiesListItem } from '@c8y/ngx-components';
import { ROUTE_EXTENSIONS, SharedModule } from '../../shared';
import { gettext } from '@c8y/ngx-components/gettext';

interface ExtensionEntry {
  eventName: string;
  fqnClassName: string;
  description?: string;
  version?: string;
  message: string;
  extensionType: string;
  direction: string;
  loaded: boolean;
  parameter?: Record<string, unknown>;
}

interface ExtensionWithEntries extends IManagedObject {
  extensionEntries?: ExtensionEntry[];
  external?: boolean;
  manifest?: {
    version?: string;
  };
}

@Component({
  selector: 'd11r-mapping-extension-properties',
  templateUrl: './extension-properties.component.html',
  styleUrls: ['../../shared/mapping/mapping.style.css'],
  styles: [`
    /* Label and value stay close together instead of at opposite ends of a very wide row. */
    :host ::ng-deep c8y-properties-list { display: block; max-width: 880px; }
    :host ::ng-deep c8y-properties-list .text-break, :host ::ng-deep c8y-properties-list [class*='col'] { word-break: break-word; }
  `],
  changeDetection: ChangeDetectionStrategy.OnPush,
  standalone: true,
  imports: [CoreModule, SharedModule]
})
export class ExtensionPropertiesComponent implements OnInit {
  extension: ExtensionWithEntries;
  directionFilter: 'ANY' | 'INBOUND' | 'OUTBOUND' = 'ANY';
  readonly LINK = ROUTE_EXTENSIONS;

  constructor(private route: ActivatedRoute) {}

  ngOnInit(): void {
    const { extensions } = this.route.snapshot.data;

    if (!extensions || extensions.length === 0) {
      console.error('No extension data available');
      return;
    }

    this.extension = extensions[0];
  }

  get hasExtensionEntries(): boolean {
    return this.extension?.extensionEntries?.length > 0;
  }

  get filteredEntries(): ExtensionEntry[] {
    const entries = this.extension?.extensionEntries ?? [];
    if (this.directionFilter === 'ANY') return entries;
    return entries.filter(e => e.direction === this.directionFilter);
  }

  get extensionType(): string {
    return this.extension?.external ? 'External' : 'Internal';
  }

  getEntryProperties(entry: ExtensionEntry): PropertiesListItem[] {
    // Event name and direction are already in the row header, so they are not repeated here.
    const properties: PropertiesListItem[] = [
      { label: gettext('Event Implementation'), key: 'fqnClassName' }
    ];

    if (entry.version) {
      properties.push({ label: gettext('Version'), key: 'version' });
    }

    properties.push(
      { label: gettext('Message'), key: 'message' },
      { label: gettext('Type'), key: 'extensionType' }
    );

    return properties;
  }

  configurationToYaml(configuration: Record<string, unknown> | undefined): string {
    if (!configuration) {
      return '';
    }
    try {
      return jsYaml.dump(configuration, { indent: 2 });
    } catch {
      return JSON.stringify(configuration, null, 2);
    }
  }
}
