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
import { NgModule } from '@angular/core';
import { FORMLY_CONFIG, FormlyFieldConfig } from '@ngx-formly/core';
import { TranslateService } from '@ngx-translate/core';
import { translateFormlyProps } from './component/formly/translate-props.extension';
import { TextareaTypeComponent } from './component/formly/textarea.type.component';
import { FormatStringPipe } from './misc/format-string.pipe';
import { InputListFormlyComponent } from './component/formly/input-list-formly.component';
import { provideEchartsCore } from 'ngx-echarts';
import { CapitalizeCasePipe } from './misc/capitalize-case.pipe';
import { FilterJsonPipe } from './misc/filter-json.pipe';
import { Base64DecodePipe } from './misc/base64-decode.pipe';
import { CamelCasePipe } from './misc/camel-case.pipe';
import { InputTypeComponent } from './component/formly/input.type.component';
import { SuggestInputTypeComponent } from './component/suggest-input/suggest-input.type.component';
import { JsonataInputTypeComponent } from './component/jsonata-input/jsonata-input.type.component';
import { CustomFormFieldWrapperComponent } from './component/formly/custom-form-field-wrapper.component';

@NgModule({
  imports: [
    CamelCasePipe,
    FormatStringPipe,
    CapitalizeCasePipe,
    Base64DecodePipe,
    FilterJsonPipe,
    InputTypeComponent,
    JsonataInputTypeComponent,
    TextareaTypeComponent,
    InputListFormlyComponent
  ],
  exports: [
    CamelCasePipe,
    FormatStringPipe,
    CapitalizeCasePipe,
    Base64DecodePipe,
    FilterJsonPipe,
    InputTypeComponent,
    JsonataInputTypeComponent,
    TextareaTypeComponent,
    InputListFormlyComponent
  ],
  providers: [CamelCasePipe, FormatStringPipe, CapitalizeCasePipe, Base64DecodePipe, FilterJsonPipe,
    provideEchartsCore({ echarts: () => import('echarts') }),
    {
      // The texts of every form field (label, placeholder, description, tooltip) are translated here.
      provide: FORMLY_CONFIG,
      multi: true,
      useFactory: translateFormlyProps,
      deps: [TranslateService]
    },
    {
      provide: FORMLY_CONFIG,
      multi: true,
      useValue: {
        types: [
          {
            name: 'd11r-textarea',
            component: TextareaTypeComponent
          },
          {
            name: 'd11r-input',
            component: InputTypeComponent
          },
          {
            name: 'd11r-suggest-input',
            component: SuggestInputTypeComponent
          },
          {
            name: 'd11r-jsonata-input',
            component: JsonataInputTypeComponent
          },
          { name: 'enum', extends: 'select' },
          { name: 'boolean', extends: 'checkbox' },
          {
            name: 'd11r-input-list',
            component: InputListFormlyComponent // You'll need to create this wrapper component
          }
        ],
        wrappers: [
          {
            name: 'd11r-wrapper-form-field',
            component: CustomFormFieldWrapperComponent
          }
        ],
        extensions: [
          {
            // Stamp every leaf form field with data-cy="dm-field-<key>" so end-to-end tests
            // can address fields without relying on generated ids or labels.
            name: 'dm-field-data-cy',
            extension: {
              onPopulate(field: FormlyFieldConfig) {
                if (field.key !== undefined && field.key !== null && !field.fieldGroup) {
                  // path segments and dots become dashes: 'properties.mqttHost' -> dm-field-properties-mqttHost
                  const key = ([] as (string | number)[]).concat(field.key as never).join('-').replace(/\./g, '-');
                  field.props = {
                    ...field.props,
                    attributes: { 'data-cy': `dm-field-${key}`, ...field.props?.attributes }
                  };
                }
              }
            }
          }
        ],
      }
    }
  ]
})
export class SharedModule { }