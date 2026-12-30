import { describe, expect, it } from 'vitest';
import { render, screen } from '@testing-library/react';
import { ApprovalPackageViewer } from './ApprovalPackageViewer';

const basePreview = {
  runId: 'run-1',
  vulnerabilityId: 'VULN-1',
  repository: 'owner/repo',
  baseBranch: 'main',
  baseSha: 'abc123',
  branchName: 'auditagent/fix-vuln-1',
  changedFiles: ['src/App.java'],
  diff: '--- a/src/App.java\n+++ b/src/App.java\n@@ -1 +1 @@\n-old\n+new\n',
  verification: {
    BUILD: 'mvn compile succeeded',
    RESCAN: '0 findings',
  },
};

describe('ApprovalPackageViewer', () => {
  it('renders PASS independent verifier verdict and reasons', () => {
    render(
      <ApprovalPackageViewer
        approvalPreview={{
          ...basePreview,
          verification: {
            ...basePreview.verification,
            INDEPENDENT_VERIFIER: JSON.stringify({
              verdict: 'PASS',
              reasons: ['Parameterized query eliminates SQLi'],
              attempt: 1,
              maxAttempts: 2,
              diffTruncated: false,
            }),
          },
        }}
      />
    );

    const card = screen.getByTestId('independent-verifier-verdict');
    expect(card).toHaveTextContent('PASS');
    expect(card).toHaveTextContent('Attempt 1/2');
    expect(card).toHaveTextContent('Parameterized query eliminates SQLi');
    expect(screen.getByText('BUILD')).toBeInTheDocument();
  });

  it('renders FAIL independent verifier verdict with review warning', () => {
    render(
      <ApprovalPackageViewer
        approvalPreview={{
          ...basePreview,
          verification: {
            ...basePreview.verification,
            INDEPENDENT_VERIFIER: JSON.stringify({
              verdict: 'FAIL',
              reasons: ['Still allows unvalidated ORDER BY'],
              attempt: 2,
              maxAttempts: 2,
              diffTruncated: false,
            }),
          },
        }}
      />
    );

    const card = screen.getByTestId('independent-verifier-verdict');
    expect(card).toHaveTextContent('FAIL');
    expect(card).toHaveTextContent('Attempt 2/2');
    expect(card).toHaveTextContent('Review carefully before approving');
    expect(card).toHaveTextContent('Still allows unvalidated ORDER BY');
  });

  it('renders UNAVAILABLE verdict and truncation warning', () => {
    render(
      <ApprovalPackageViewer
        approvalPreview={{
          ...basePreview,
          verification: {
            ...basePreview.verification,
            INDEPENDENT_VERIFIER: JSON.stringify({
              verdict: 'UNAVAILABLE',
              reasons: ['Verifier unavailable: timeout'],
              attempt: 1,
              maxAttempts: 2,
              diffTruncated: true,
            }),
          },
        }}
      />
    );

    const card = screen.getByTestId('independent-verifier-verdict');
    expect(card).toHaveTextContent('UNAVAILABLE');
    expect(card).toHaveTextContent('Verifier unavailable: timeout');
    expect(card).toHaveTextContent('truncated');
  });
});
