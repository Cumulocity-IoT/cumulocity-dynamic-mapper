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
import { CellRendererContext } from '@c8y/ngx-components';
import { MappingService } from '../core/mapping.service';

@Component({
  selector: 'd11r-mapping-id-renderer',
  template: `
    <a href=""
      class="interact"
      [attr.data-cy]="'dm-mapping-id-' + context.item.id"
      title="{{ context.value }} ({{ context.item.id }} - {{ context.item.mapping.mappingType}} - {{ context.item.mapping.transformationType }})"
      (click)="$event.preventDefault(); updateMapping()"
    >
      {{ context.value }}
    </a>
  `,
  changeDetection: ChangeDetectionStrategy.OnPush,
  standalone: true,
  imports: []
})
export class MappingIdCellRendererComponent {
  constructor(
    public context: CellRendererContext,
    public mappingService: MappingService
  ) {}
  async updateMapping() {
    const { mapping } = this.context.item;
    this.mappingService.initiateUpdateMapping({ mapping, id: mapping.id });
  }
}
