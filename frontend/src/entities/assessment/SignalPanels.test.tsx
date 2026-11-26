import { describe, expect, it } from 'vitest';
import { screen, within } from '@testing-library/react';
import { axe } from 'vitest-axe';
import { renderIn } from '@/test/render';
import {
  explanationGenerated, dupFound, mlElevated, mlFailed, mlLow, mlPending, mlUnavailable, policyViolation,
} from '@/test/fixtures';
import { AiExplanationView, DuplicatePanel, EvidenceSummaryPanel, MlPanel, PolicyPanel } from './SignalPanels';
import { SignalBadges } from './SignalBadges';

describe('signal panels are distinct and labelled with text', () => {
  it('renders Policy, Duplicate, ML, evidence summary and AI as separate headed regions', () => {
    renderIn(
      <>
        <PolicyPanel policy={policyViolation} />
        <DuplicatePanel duplicate={dupFound} />
        <MlPanel ml={mlElevated} />
        <EvidenceSummaryPanel summary={{ items: [{ evidenceRef: 'POL-1', fact: 'HOTEL expense of CAD 680.00 exceeds the CAD 350.00 limit.' }] }} />
        <AiExplanationView e={explanationGenerated} />
      </>,
    );
    for (const id of ['signal-policy', 'signal-duplicate', 'signal-ml', 'signal-evidence', 'signal-ai']) expect(screen.getByTestId(id)).toBeInTheDocument();
    const headings = screen.getAllByRole('heading', { level: 2 }).map((h) => h.textContent);
    expect(headings).toEqual(['Policy', 'Duplicate check', 'ML risk assessment', 'Evidence summary', 'AI explanation']);
    // every status has a text label, not only an icon or colour
    expect(within(screen.getByTestId('signal-policy')).getByText('Violation - Exceeds limit')).toBeInTheDocument();
    expect(within(screen.getByTestId('signal-duplicate')).getByText(/Possible duplicate \(exact baseline\)/)).toBeInTheDocument();
    expect(within(screen.getByTestId('signal-ml')).getByText('Elevated risk')).toBeInTheDocument();
    expect(within(screen.getByTestId('signal-ml')).getByText(/normalized score, not a probability/)).toBeInTheDocument();
    expect(within(screen.getByTestId('signal-ml')).getByText(/Observed/)).toBeInTheDocument();
    expect(within(screen.getByTestId('signal-ml')).getByText(/Inferred/)).toBeInTheDocument();
  });

  it('shows money verbatim from API strings (excess 330.00)', () => {
    renderIn(<PolicyPanel policy={policyViolation} />);
    expect(screen.getAllByText('CAD 330.00').length).toBeGreaterThan(0);
    expect(screen.getAllByText('CAD 350.00').length).toBeGreaterThan(0);
  });

  it.each([['pending', mlPending, 'Scoring pending'], ['failed', mlFailed, 'Scoring failed'], ['unavailable', mlUnavailable, 'Unavailable']])(
    'ML %s is never shown as zero, low or a score', (_n, ml, label) => {
      renderIn(<MlPanel ml={ml} />);
      const panel = screen.getByTestId('signal-ml');
      expect(within(panel).getByText(label)).toBeInTheDocument();
      expect(panel.textContent).not.toMatch(/Low risk/i);
      expect(panel.textContent).not.toMatch(/\b0\.00\b|\b0\b%?/);
      expect(panel.textContent).not.toMatch(/Score \d/);
      expect(panel.textContent).not.toMatch(/threshold/i);
    },
  );

  it('a missing ML assessment is Unavailable, not zero', () => {
    renderIn(<MlPanel ml={null} />);
    expect(within(screen.getByTestId('signal-ml')).getByText('Unavailable')).toBeInTheDocument();
  });

  it('a succeeded low-risk score is shown with its threshold', () => {
    renderIn(<MlPanel ml={mlLow} />);
    const panel = screen.getByTestId('signal-ml');
    expect(within(panel).getByText('Low risk')).toBeInTheDocument();
    expect(panel.textContent).toMatch(/Score 0\.31 \(threshold 0\.72\)/);
  });

  it('queue badges show text for each of the three signals and never a score for unavailable ML', () => {
    renderIn(<SignalBadges item={{ policy: { overall: 'VIOLATION', incomplete: false }, duplicate: { status: 'NO_MATCH' }, ml: { status: 'FAILED', riskLevel: null, score: null } }} />);
    expect(screen.getByText('Policy: Violation')).toBeInTheDocument();
    expect(screen.getByText('Duplicate: No match')).toBeInTheDocument();
    expect(screen.getByText('ML: Scoring failed')).toBeInTheDocument();
    expect(screen.queryByText(/score/i)).toBeNull();
  });

  it('labels AI content as AI-generated and shows the system-rendered fact apart from the AI note', () => {
    renderIn(<AiExplanationView e={explanationGenerated} />);
    const ai = screen.getByTestId('signal-ai');
    expect(within(ai).getByText('AI-generated, advisory')).toBeInTheDocument();
    expect(within(ai).getByText('AI-generated summary')).toBeInTheDocument();
    expect(within(ai).getByText(/Fact \(system-rendered, not AI\):/)).toBeInTheDocument();
    expect(within(ai).getByText(/AI note:/)).toBeInTheDocument();
    expect(within(ai).getByText('Current')).toBeInTheDocument();
    expect(ai.textContent).toMatch(/provider claude/);
    expect(ai.textContent).toMatch(/prompt expl-v2/);
  });

  it('shows derived stale state and never text for WITHHELD', () => {
    renderIn(<AiExplanationView e={{ ...explanationGenerated, current: false, stale: true, staleReason: 'EVIDENCE_CHANGED' }} />);
    expect(screen.getByText('Out of date')).toBeInTheDocument();
    expect(screen.getByText('Evidence changed since this explanation was generated.')).toBeInTheDocument();
  });

  it('WITHHELD shows no generated text, only the check failure', () => {
    renderIn(<AiExplanationView e={{ ...explanationGenerated, status: 'WITHHELD', current: false, summary: null, findings: null, recommendedChecks: null, limitations: null, reasons: ['FINDING_EVIDENCE_MISMATCH'] }} />);
    const ai = screen.getByTestId('signal-ai');
    expect(ai.textContent).toMatch(/withheld because it failed automatic checks/);
    expect(ai.textContent).not.toMatch(/hotel expense is above/i);
  });

  it('has no axe violations', async () => {
    const { container } = renderIn(
      <main>
        <PolicyPanel policy={policyViolation} />
        <DuplicatePanel duplicate={dupFound} />
        <MlPanel ml={mlPending} />
        <AiExplanationView e={explanationGenerated} />
      </main>,
    );
    expect(await axe(container, { rules: { 'color-contrast': { enabled: false } } })).toHaveNoViolations();
  });
});
