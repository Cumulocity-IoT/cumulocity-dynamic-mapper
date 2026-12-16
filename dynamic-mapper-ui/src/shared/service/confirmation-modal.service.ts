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
import { BsModalRef, BsModalService } from 'ngx-bootstrap/modal';
import { gettext } from '@c8y/ngx-components/gettext';
import { TranslateService } from '@ngx-translate/core';
import { firstValueFrom } from 'rxjs';
import { ConfirmationModalComponent } from '../component/confirmation/confirmation-modal.component';

/**
 * Configuration options for a confirmation dialog
 */
export interface ConfirmationConfig {
  /** Dialog title */
  title: string;
  /** Dialog message/content */
  message: string;
  /** Optional switch shown under the message (off by default) */
  toggleLabel?: string;
  /** Optional label overrides for buttons */
  labels?: {
    ok?: string;
    cancel?: string;
  };
}

/**
 * Service for managing confirmation dialogs across the application.
 * Provides a consistent interface for showing confirmation modals and handling user responses.
 */
@Injectable({
  providedIn: 'root'
})
export class ConfirmationModalService {
  private readonly bsModalService = inject(BsModalService);
  private readonly translateService = inject(TranslateService);

  /**
   * Show a confirmation modal and wait for user response
   * @param config Configuration for the confirmation dialog
   * @returns Promise resolving to true if confirmed, false if cancelled
   */
  async confirm(config: ConfirmationConfig): Promise<boolean> {
    return (await this.confirmWithToggle(config)).confirmed;
  }

  /**
   * Like {@link confirm}, for a dialog that carries a switch (`config.toggleLabel`).
   * @returns whether the user confirmed, and the state of the switch at that moment
   */
  async confirmWithToggle(config: ConfirmationConfig): Promise<{ confirmed: boolean; toggled: boolean }> {
    const initialState = {
      toggleLabel: config.toggleLabel,
      title: config.title,
      message: config.message,
      labels: {
        ok: config.labels?.ok || 'OK',
        cancel: config.labels?.cancel || 'Cancel'
      }
    };

    const modalRef: BsModalRef = this.bsModalService.show(
      ConfirmationModalComponent,
      { initialState }
    );

    try {
      const result = await firstValueFrom(modalRef.content!.closeSubject);
      const confirmed = (result as boolean) || false;
      return { confirmed, toggled: confirmed && modalRef.content!.toggleValue };
    } catch (error) {
      // Handle case where modal is dismissed without response
      return { confirmed: false, toggled: false };
    }
  }

  /**
   * Show a deletion confirmation dialog
   * @param itemName Name of the item being deleted
   * @param multiple Whether multiple items are being deleted
   * @returns Promise resolving to true if confirmed, false if cancelled
   */
  async confirmDeletion(itemName: string, multiple: boolean = false): Promise<boolean> {
    return this.confirm({
      title: this.translateService.instant(
        multiple ? gettext('Delete {{itemName}}s') : gettext('Delete {{itemName}}'),
        { itemName }
      ),
      message: this.translateService.instant(
        multiple
          ? gettext('You are about to delete multiple {{itemName}}s. Do you want to proceed to delete ALL?')
          : gettext('You are about to delete this {{itemName}}. Do you want to proceed?'),
        { itemName }
      ),
      labels: {
        ok: 'Delete',
        cancel: 'Cancel'
      }
    });
  }

  /**
   * Show a generic warning confirmation dialog
   * @param title Dialog title
   * @param message Warning message
   * @returns Promise resolving to true if confirmed, false if cancelled
   */
  async confirmWarning(title: string, message: string): Promise<boolean> {
    return this.confirm({
      title,
      message,
      labels: {
        ok: 'Proceed',
        cancel: 'Cancel'
      }
    });
  }

  /**
   * Show a save confirmation dialog for unsaved changes
   * @returns Promise resolving to true if user wants to save, false otherwise
   */
  async confirmUnsavedChanges(): Promise<boolean> {
    return this.confirm({
      title: gettext('Unsaved Changes'),
      message: gettext('You have unsaved changes. Do you want to save before leaving?'),
      labels: {
        ok: 'Save',
        cancel: 'Discard'
      }
    });
  }
}
