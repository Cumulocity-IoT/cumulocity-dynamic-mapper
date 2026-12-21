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

import { ChangeDetectionStrategy, Component } from '@angular/core';
import { CellRendererContext, CoreModule } from '@c8y/ngx-components';

@Component({
  selector: 'd11r-mapping-renderer-deployment',
  template: `
    @for (con of connectors; track con) {
      <div>
        <span class="text-12 tag tag--success" [attr.data-cy]="'dm-mapping-deployment-' + context.item.id + '-' + con.name">{{ con.name }}</span>
      </div>
    }
    @if (showNoConnectorWarning) {
      <div>
        <span class="text-12 tag tag--danger" [attr.data-cy]="'dm-mapping-deployment-none-' + context.item.id">No active connector</span>
      </div>
    }
    @if (showNotDeployed) {
      <div>
        <span class="text-12 tag tag--default" [attr.data-cy]="'dm-mapping-deployment-inactive-' + context.item.id">{{ 'Not deployed' | translate }}</span>
      </div>
    }
    `,
  changeDetection: ChangeDetectionStrategy.OnPush,
  standalone: true,
  imports: [CoreModule]
})
export class MappingDeploymentRendererComponent {
  constructor(public readonly context: CellRendererContext) {}

  get connectors() {
    return this.context.value;
  }

  get showNoConnectorWarning(): boolean {
    return this.context.item.mapping.active && !this.connectors;
  }

  /** Inactive mapping without connectors: say so instead of leaving the cell blank. */
  get showNotDeployed(): boolean {
    return !this.context.item.mapping.active && !this.connectors;
  }
}
