import { describe, expect, it } from 'vitest';
import { screen, within } from '@testing-library/react';
import { http, HttpResponse } from 'msw';
import { server } from '@/test/server';
import { renderIn } from '@/test/render';
import { T, monitoring, monitoringEmpty } from '@/test/fixtures';
import MonitoringPage, { DISCLAIMER, MonitoringView } from './MonitoringPage';

describe('monitoring dashboard', () => {
  it('renders a zero denominator as Unavailable with the reason, never as 0%', () => {
    renderIn(<MonitoringView s={monitoringEmpty()} />);
    const coverage = screen.getByRole('region', { name: 'Feedback coverage' });
    expect(within(coverage).getByText('Unavailable')).toBeInTheDocument();
    expect(within(coverage).getByText('No assessments in the period.')).toBeInTheDocument();
    expect(within(screen.getByRole('region', { name: 'Usefulness rate per risk level' })).getByText('No rated feedback in this period.')).toBeInTheDocument();
    expect(within(screen.getByRole('region', { name: 'Inference' })).getByText('No inference in this period')).toBeInTheDocument();
    expect(document.body.textContent).not.toMatch(/\b0(\.0)?%/);
    expect(within(screen.getByRole('region', { name: 'Drift' })).getByText('Insufficient reference data')).toBeInTheDocument();
  });

  it('shows coverage and usefulness as separate measures with printed denominators', () => {
    renderIn(<MonitoringView s={monitoring()} />);
    const coverage = screen.getByRole('region', { name: 'Feedback coverage' });
    expect(coverage.textContent).toMatch(/7\.8%/);
    expect(coverage.textContent).toMatch(/31 of 398 assessments/);
    expect(coverage.textContent).toMatch(/cohort assessments with at least one ML feedback record/);
    const useful = screen.getByRole('region', { name: 'Usefulness rate per risk level' });
    expect(useful.textContent).toMatch(/USEFUL 7 of 10 rated/);
    expect(useful.textContent).toMatch(/70%/);
    expect(useful.textContent).toMatch(/Inconclusive \(counted separately, not in the rate\): 2/);
    expect(screen.queryByText(/accuracy/i, { selector: 'h2' })).toBeNull(); // never merged under one "quality" label
    expect(screen.getByText(DISCLAIMER)).toBeInTheDocument();
    expect(screen.getByText(/Feedback recorded up to/)).toBeInTheDocument();
  });

  it('keeps failed and unavailable counts separate and treats a null p99 as unavailable', () => {
    renderIn(<MonitoringView s={monitoring()} />);
    const inf = screen.getByRole('region', { name: 'Inference' });
    expect(inf.textContent).toMatch(/Attempted 412 · Succeeded 398 · Failed 14 · Unavailable 4/);
    expect(inf.textContent).toMatch(/p99 unavailable \(needs 100 samples\)/);
  });

  it('a zero-denominator usefulness level with null rate is Unavailable, not 0%', () => {
    const s = monitoring();
    s.feedback.usefulness = { ELEVATED: { useful: 0, notUseful: 0, usefulRate: { value: null, status: 'UNAVAILABLE', numerator: 0, denominator: 0 } } };
    renderIn(<MonitoringView s={s} />);
    const useful = screen.getByRole('region', { name: 'Usefulness rate per risk level' });
    expect(within(useful).getByText('Unavailable')).toBeInTheDocument();
    expect(useful.textContent).not.toMatch(/0%/);
  });

  it('loads through the page with the echoed filters', async () => {
    let query = '';
    server.use(http.get(`*/api/v1/tenants/${T}/monitoring/summary`, ({ request }) => { query = new URL(request.url).search; return HttpResponse.json(monitoringEmpty()); }));
    renderIn(<MonitoringPage />);
    expect(await screen.findByText(DISCLAIMER)).toBeInTheDocument();
    expect(query).toMatch(/from=\d{4}-\d{2}-\d{2}/);
    expect(query).toMatch(/to=\d{4}-\d{2}-\d{2}/);
  });
});
