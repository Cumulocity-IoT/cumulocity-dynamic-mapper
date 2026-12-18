import { TestBed } from '@angular/core/testing';
import { TranslateService } from '@ngx-translate/core';
import { BsModalService } from 'ngx-bootstrap/modal';
import { Subject } from 'rxjs';
import { ConfirmationModalService } from './confirmation-modal.service';

describe('ConfirmationModalService.confirmWithToggle', () => {
  let service: ConfirmationModalService;
  let modals: jasmine.SpyObj<BsModalService>;
  let closeSubject: Subject<boolean>;
  let content: { closeSubject: Subject<boolean>; toggleValue: boolean };

  beforeEach(() => {
    modals = jasmine.createSpyObj<BsModalService>('BsModalService', ['show']);
    closeSubject = new Subject();
    content = { closeSubject, toggleValue: false };
    modals.show.and.returnValue({ content } as never);
    TestBed.configureTestingModule({
      providers: [
        { provide: BsModalService, useValue: modals },
        { provide: TranslateService, useValue: jasmine.createSpyObj('TranslateService', ['instant']) }
      ]
    });
    service = TestBed.inject(ConfirmationModalService);
  });

  const config = { title: 't', message: 'm', toggleLabel: 'switch' };

  it('passes the switch label to the modal', () => {
    void service.confirmWithToggle(config);
    expect((modals.show.calls.mostRecent().args[1] as { initialState: { toggleLabel: string } }).initialState.toggleLabel)
      .toBe('switch');
  });

  it('returns the switch state when confirmed', async () => {
    const result = service.confirmWithToggle(config);
    content.toggleValue = true;
    closeSubject.next(true);

    expect(await result).toEqual({ confirmed: true, toggled: true });
  });

  it('reports the switch as off when cancelled, whatever its state', async () => {
    const result = service.confirmWithToggle(config);
    content.toggleValue = true;
    closeSubject.next(false);

    expect(await result).toEqual({ confirmed: false, toggled: false });
  });

  it('keeps confirm() returning a plain boolean', async () => {
    const result = service.confirm(config);
    closeSubject.next(true);

    expect(await result).toBeTrue();
  });
});
