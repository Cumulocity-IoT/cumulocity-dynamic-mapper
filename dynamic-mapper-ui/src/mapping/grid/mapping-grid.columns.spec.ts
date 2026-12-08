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
import { Column } from '@c8y/ngx-components';
import { keepLastSortedColumn } from './mapping-grid.columns';

describe('keepLastSortedColumn', () => {
  const cols = (orders: Record<string, string>): Column[] =>
    ['name', 'mappingTopic', 'active'].map(name => ({ name, sortOrder: orders[name] ?? '' }) as Column);

  it('leaves a single sorted column alone', () => {
    const input = cols({ name: 'asc' });
    const { columns, state } = keepLastSortedColumn(input, {});
    expect(columns).toBe(input);
    expect(state).toEqual({ name: 'asc' });
  });

  it('keeps only the column that changed last', () => {
    const { columns, state } = keepLastSortedColumn(cols({ name: 'asc', active: 'asc' }), { name: 'asc' });
    expect(columns.map(c => c.sortOrder)).toEqual(['', '', 'asc']);
    expect(state).toEqual({ active: 'asc' });
  });

  it('treats a direction flip on the sorted column as the change', () => {
    const { columns } = keepLastSortedColumn(cols({ name: 'desc', active: 'asc' }), { name: 'asc', active: 'asc' });
    expect(columns.map(c => c.sortOrder)).toEqual(['desc', '', '']);
  });

  it('returns empty state when nothing is sorted', () => {
    expect(keepLastSortedColumn(cols({}), { name: 'asc' }).state).toEqual({});
  });
});
