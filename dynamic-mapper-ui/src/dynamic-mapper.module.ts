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
import { FormsModule, ReactiveFormsModule } from '@angular/forms';
import {
  AlertService,
  CommonModule,
  CoreModule,
  DynamicFormsModule,
  hookNavigator,
  RealtimeModule
} from '@c8y/ngx-components';
import { ModalModule } from 'ngx-bootstrap/modal';
import { ServiceConfigurationModule } from './configuration/service-configuration.module';
import { ExtensionModule } from './extension/extension.module';
import { MappingTreeModule } from './mapping-tree/mapping-tree.module';
import { MappingModule } from './mapping/mapping.module';
import { MonitoringModule } from './monitoring/monitoring.module';
import { FormlyPresetModule } from '@ngx-formly/core/preset';
import {
  checkVersionCompatibility,
  MappingNavigationFactory,
  SharedService,
} from './shared';
import { gettext } from '@c8y/ngx-components/gettext';
import packageJson from '../package.json';
import { TestingModule } from './test-device/testing.module';
import './shared/styles/shared.css';
import { ConnectorConfigurationModule } from './connector';
import { DocModule } from './introduction/doc.module';

@NgModule({
  imports: [
    CoreModule,
    DocModule,
    TestingModule,
    MappingModule,
    MappingTreeModule,
    MonitoringModule,
    ServiceConfigurationModule,
    ConnectorConfigurationModule,
    ExtensionModule,
    FormsModule,
    ModalModule,
    ReactiveFormsModule,
    DynamicFormsModule,
    CommonModule,
    DynamicFormsModule,
    FormlyPresetModule,
    RealtimeModule
  ],
  providers: [
    hookNavigator(MappingNavigationFactory),
  ],
})
export class DynamicMapperModule {
  constructor(shared: SharedService, alert: AlertService) {
    void DynamicMapperModule.warnOnVersionMismatch(shared, alert);
  }

  /** Warns when the installed UI package and the deployed microservice are not the same release line. */
  private static async warnOnVersionMismatch(shared: SharedService, alert: AlertService): Promise<void> {
    try {
      const { backendVersion } = await shared.getFeatures();
      const uiVersion = packageJson.version;
      const result = checkVersionCompatibility(uiVersion, backendVersion);
      if (result === 'ui-outdated') {
        alert.add({
          type: 'warning',
          timeout: 0,
          text: gettext('The Dynamic Mapper UI is outdated and not compatible with the microservice. Update the UI package to the microservice version.'),
          detailedData: `UI: ${uiVersion}, microservice: ${backendVersion}`
        });
      } else if (result === 'backend-outdated') {
        alert.add({
          type: 'warning',
          timeout: 0,
          text: gettext('The Dynamic Mapper microservice is outdated and not compatible with the UI. Update the microservice to the UI version.'),
          detailedData: `UI: ${uiVersion}, microservice: ${backendVersion ?? 'unknown (older than 6.6.5)'}`
        });
      } else if (result === 'patch-mismatch') {
        alert.add({
          type: 'info',
          timeout: 10000,
          text: gettext('The Dynamic Mapper UI and microservice versions differ. Consider updating both to the same version.'),
          detailedData: `UI: ${uiVersion}, microservice: ${backendVersion}`
        });
      }
    } catch (error) {
      console.warn('Could not check UI and microservice version compatibility', error);
    }
  }
}
