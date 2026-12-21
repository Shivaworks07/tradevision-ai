import { ComponentFixture, TestBed } from '@angular/core/testing';
import { provideRouter } from '@angular/router';
import { of } from 'rxjs';
import { StrategyPlansComponent } from './strategy-plans.component';
import { BrokerService } from '../../services/broker.service';
import { StrategyPlanService } from '../../services/strategy-plan.service';

describe('StrategyPlansComponent trading styles', () => {
  let fixture: ComponentFixture<StrategyPlansComponent>;
  let comp: StrategyPlansComponent;
  let plans: jasmine.SpyObj<StrategyPlanService>;

  const plan = (over: any) => ({
    id: 'p1', credentialId: 'c1', name: 'Default', defaultPlan: true, enabled: true, timeframe: '1h', direction: 'LONG',
    enabledSymbols: [], dynamicUniverseEnabled: false, dynamicUniverseMaxSymbols: 10, riskPerTradePercent: 1, maxConcurrentTrades: 1,
    maxCapital: null, maxHoldMinutes: null, exitOnSignalReversal: false, exitOnRiskEmergency: true, minConfidence: 75,
    cooldownMinutes: 15, sessionMode: 'ALWAYS_ON', sessionStart: null, sessionEnd: null, sessionTimezone: 'UTC', sessionDays: [],
    endOfSessionAction: 'CLOSE_POSITIONS', ...over,
  });

  beforeEach(() => {
    const broker = jasmine.createSpyObj('BrokerService', ['list', 'getRiskProfile']);
    broker.list.and.returnValue(of({ data: [{ id: 'c1', broker: 'BINANCE', mode: 'PAPER', keyHint: 'KkWz' }] }));
    broker.getRiskProfile.and.returnValue(of({ data: { riskPerTradePercent: 1, minConfidence: 72, enabledSymbols: ['BTCUSDT', 'ONDOUSDT'] } }));
    plans = jasmine.createSpyObj('StrategyPlanService', ['list', 'create', 'update', 'setEnabled', 'delete']);
    plans.list.and.returnValue(of({ data: [plan({}), plan({ id: 'p2', name: 'Intraday', defaultPlan: false, timeframe: '15m', maxHoldMinutes: 480 })] }) as any);
    plans.create.and.returnValue(of({ message: 'Saved.' }) as any);
    TestBed.configureTestingModule({
      imports: [StrategyPlansComponent],
      providers: [provideRouter([]), { provide: BrokerService, useValue: broker }, { provide: StrategyPlanService, useValue: plans }],
    });
    fixture = TestBed.createComponent(StrategyPlansComponent);
    comp = fixture.componentInstance;
    fixture.detectChanges();
  });

  afterEach(() => fixture.destroy());

  it('marks each plan as intraday or swing', () => {
    const names = Array.from(fixture.nativeElement.querySelectorAll('.sp-plan-name') as NodeListOf<HTMLElement>).map(e => e.textContent);
    expect(names[0]).toContain('Swing');
    expect(names[1]).toContain('Intraday');
    expect(fixture.nativeElement.textContent).toContain('Out within 8h');
    expect(comp.styleOf({ timeframe: '4h', maxHoldMinutes: 720 })).toBe('Intraday');
    expect(comp.styleOf({ timeframe: '1d', maxHoldMinutes: null })).toBe('Swing');
  });

  it('opens a ready-made intraday plan on the coins already chosen, for review before saving', () => {
    comp.openPreset('INTRADAY');
    expect(comp.showForm()).toBeTrue();
    expect(comp.form).toEqual(jasmine.objectContaining({
      credentialId: 'c1', name: 'Intraday', timeframe: '15m', maxHoldMinutes: 480, exitOnSignalReversal: true,
      maxConcurrentTrades: 2, minConfidence: 72, enabledSymbols: ['BTCUSDT', 'ONDOUSDT'],
    }));
    expect(comp.enabledSymbolsCsv).toBe('BTCUSDT,ONDOUSDT');
    expect(plans.create).not.toHaveBeenCalled();

    comp.save();
    expect(plans.create).toHaveBeenCalledWith(jasmine.objectContaining({ name: 'Intraday', timeframe: '15m' }));
  });

  it('opens a ready-made swing plan that holds until the stop-loss or target', () => {
    comp.openPreset('SWING');
    expect(comp.form).toEqual(jasmine.objectContaining({ name: 'Swing', timeframe: '4h', maxHoldMinutes: null, cooldownMinutes: 240 }));
  });
});
