import { TestBed } from '@angular/core/testing';
import { provideHttpClient } from '@angular/common/http';
import { provideHttpClientTesting } from '@angular/common/http/testing';
import { provideRouter } from '@angular/router';
import { of } from 'rxjs';
import { PositionsComponent } from './positions.component';

describe('PositionsComponent', () => {
  let component: PositionsComponent;

  beforeEach(async () => {
    await TestBed.configureTestingModule({
      imports: [PositionsComponent],
      providers: [provideHttpClient(), provideHttpClientTesting(), provideRouter([])]
    }).compileComponents();
    component = TestBed.createComponent(PositionsComponent).componentInstance;
  });

  it('closeAll asks first, and does nothing when declined', () => {
    component.selectedCredentialId = 'c1';
    const call = spyOn((component as any).positionService, 'closeAll').and.returnValue(of({ success: true, data: { notClosed: [] } }));
    spyOn(component, 'refresh');
    const ask = spyOn(window, 'confirm').and.returnValue(false);
    component.closeAll();
    expect(call).not.toHaveBeenCalled();
    ask.and.returnValue(true);
    component.closeAll();
    expect(call).toHaveBeenCalledWith('c1');
  });
});
