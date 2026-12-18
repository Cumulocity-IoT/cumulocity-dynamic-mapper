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
import { gettext } from '@c8y/ngx-components/gettext';
import { TransformationType } from '../../shared';

/** Short, human-readable label per transformation type (gettext keys; translate when displaying). */
export const TRANSFORMATION_TYPE_LABELS: Record<string, string> = {
  [TransformationType.SMART_FUNCTION]: gettext('Smart Function'),
  [TransformationType.JSONATA]: gettext('JSONata'),
  [TransformationType.EXTENSION_JAVA]: gettext('Java extension'),
  // Legacy type is still shown for existing mappings.
  // eslint-disable-next-line @typescript-eslint/no-deprecated
  [TransformationType.DEFAULT]: gettext('Substitutions (legacy)')
};

@Component({
  selector: 'd11r-mapping-renderer-transformation-type',
  template: `<span class="text-12" [attr.data-cy]="'dm-mapping-transformation-' + context.item.id">{{ label | translate }}</span>`,
  changeDetection: ChangeDetectionStrategy.OnPush,
  standalone: true,
  imports: [CoreModule]
})
export class MappingTransformationTypeRendererComponent {
  constructor(public readonly context: CellRendererContext) {}

  get label(): string {
    const type = this.context.value as string;
    return TRANSFORMATION_TYPE_LABELS[type] ?? type ?? '';
  }
}
