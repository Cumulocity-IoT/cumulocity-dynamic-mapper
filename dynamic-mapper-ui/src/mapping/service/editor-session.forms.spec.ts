import { of } from 'rxjs';
import '../../shared';
import { Direction, Feature, Mapping, StepperConfiguration } from '../../shared';
import { buildFilterFormlyFields } from './editor-session.forms';

describe('buildFilterFormlyFields', () => {
  const admin = { userHasMappingAdminRole: true, userHasMappingCreateRole: true } as Feature;
  const noRole = { userHasMappingAdminRole: false, userHasMappingCreateRole: false } as Feature;
  // A Java extension: no substitution table, but the mapping still has a filter.
  const javaExtension = { readOnly: false, allowDefiningSubstitutions: false } as StepperConfiguration;

  const disabled = (direction: Direction, config: StepperConfiguration, feature: Feature) =>
    buildFilterFormlyFields({ direction } as Mapping, config, feature, of(''))[0].fieldGroup![0].props!.disabled;

  it('keeps the outbound filter editable when the mapping type has no substitutions (Java extension)', () => {
    expect(disabled(Direction.OUTBOUND, javaExtension, admin)).toBeFalse();
  });

  it('still locks the outbound filter for a read-only stepper or a user without a mapping role', () => {
    expect(disabled(Direction.OUTBOUND, { ...javaExtension, readOnly: true }, admin)).toBeTrue();
    expect(disabled(Direction.OUTBOUND, javaExtension, noRole)).toBeTrue();
  });

  it('keeps the inbound filter editable as well, whether or not the type has substitutions', () => {
    expect(disabled(Direction.INBOUND, javaExtension, admin)).toBeFalse();
    expect(disabled(Direction.INBOUND, { ...javaExtension, allowDefiningSubstitutions: true }, admin)).toBeFalse();
  });

  it('locks the inbound filter for a read-only stepper or a user without a mapping role', () => {
    expect(disabled(Direction.INBOUND, { ...javaExtension, readOnly: true }, admin)).toBeTrue();
    expect(disabled(Direction.INBOUND, javaExtension, noRole)).toBeTrue();
  });
});
