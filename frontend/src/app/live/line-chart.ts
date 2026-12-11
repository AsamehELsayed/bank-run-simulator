import { ChangeDetectionStrategy, Component, computed, input } from '@angular/core';

/**
 * One chart point. `y` is used only to place the point in the SVG (geometry); `label` is the API's own value,
 * already formatted, and is the only text a user reads.
 */
export interface ChartPoint {
  hour: number;
  /** null = no value at this hour (e.g. LCR undefined): the line has a gap there. */
  y: number | null;
  label: string;
}

export interface ChartSeries {
  name: string;
  color: string;
  points: readonly ChartPoint[];
}

const W = 320;
const H = 140;
const PAD_L = 4;
const PAD_R = 4;
const PAD_T = 8;
const PAD_B = 18;

/** Small dependency-free SVG line chart; scales to its container width. */
@Component({
  selector: 'app-line-chart',
  changeDetection: ChangeDetectionStrategy.OnPush,
  template: `
    <figure class="chart card">
      <figcaption>
        <span class="title">{{ title() }}</span>
        @for (s of series(); track s.name) {
          <span class="legend"><i [style.background]="s.color"></i>{{ s.name }}: {{ lastLabel(s) }}</span>
        }
      </figcaption>
      <svg [attr.viewBox]="'0 0 ' + width + ' ' + height" preserveAspectRatio="none" role="img"
           [attr.aria-label]="title()">
        @if (thresholdY() !== null) {
          <line class="threshold" [attr.x1]="padL" [attr.x2]="width - padR"
                [attr.y1]="thresholdY()" [attr.y2]="thresholdY()" />
        }
        @for (p of paths(); track p.name) {
          <path [attr.d]="p.d" [attr.stroke]="p.color" fill="none" stroke-width="2"
                vector-effect="non-scaling-stroke" />
        }
        <text class="axis" [attr.x]="padL" [attr.y]="height - 4">h0</text>
        <text class="axis end" [attr.x]="width - padR" [attr.y]="height - 4">h{{ hours() }}</text>
      </svg>
      @if (peakLabel()) {
        <div class="peak muted">peak {{ peakLabel() }}</div>
      }
    </figure>
  `,
  styles: `
    .chart { margin: 0; padding: 12px; }
    figcaption { display: flex; flex-wrap: wrap; gap: 4px 12px; font-size: 0.85rem; margin-bottom: 6px; }
    .title { font-weight: 600; width: 100%; }
    .legend i { display: inline-block; width: 10px; height: 3px; margin-right: 4px; vertical-align: middle; }
    svg { width: 100%; height: 140px; display: block; }
    .threshold { stroke: var(--bad); stroke-dasharray: 4 3; stroke-width: 1; vector-effect: non-scaling-stroke; }
    .axis { font-size: 10px; fill: var(--muted); }
    .axis.end { text-anchor: end; }
    .peak { font-size: 0.75rem; }
  `,
})
export class LineChart {
  readonly title = input.required<string>();
  readonly series = input.required<readonly ChartSeries[]>();
  /** Length of the x axis in simulated hours. */
  readonly hours = input.required<number>();
  /** Optional reference line, in the same units as `y` (e.g. LCR 1.0). */
  readonly threshold = input<number | null>(null);

  protected readonly width = W;
  protected readonly height = H;
  protected readonly padL = PAD_L;
  protected readonly padR = PAD_R;

  private readonly yMax = computed(() => {
    let max = this.threshold() ?? 0;
    for (const s of this.series()) {
      for (const p of s.points) {
        if (p.y !== null && p.y > max) max = p.y;
      }
    }
    return max > 0 ? max : 1;
  });

  /** Pixel geometry only (M4-plan decision 2); a null point starts a new segment. */
  protected readonly paths = computed(() =>
    this.series().map((s) => {
      let pen = 'M';
      const parts: string[] = [];
      for (const p of s.points) {
        if (p.y === null) {
          pen = 'M';
          continue;
        }
        parts.push(`${pen}${this.x(p.hour).toFixed(1)},${this.y(p.y).toFixed(1)}`);
        pen = 'L';
      }
      return { name: s.name, color: s.color, d: parts.join(' ') };
    }),
  );

  protected readonly thresholdY = computed(() => {
    const t = this.threshold();
    return t === null ? null : this.y(t);
  });

  /** Label of the highest point across series: an API value, not a computed one. */
  protected readonly peakLabel = computed(() => {
    let best: ChartPoint | null = null;
    for (const s of this.series()) {
      for (const p of s.points) {
        if (p.y !== null && (!best || p.y > (best.y ?? -Infinity))) best = p;
      }
    }
    return best ? `${best.label} at h${best.hour}` : '';
  });

  protected lastLabel(s: ChartSeries): string {
    return s.points.length ? s.points[s.points.length - 1].label : '—';
  }

  private x(hour: number): number {
    const span = Math.max(this.hours(), 1);
    return PAD_L + (hour / span) * (W - PAD_L - PAD_R);
  }

  private y(value: number): number {
    return PAD_T + (1 - value / this.yMax()) * (H - PAD_T - PAD_B);
  }
}
