import { lazy, memo, Suspense } from 'react';
import { useApi } from '../context/ApiContext';
import { useAuth } from '../context/AuthContext';
import { useModals } from '../context/ModalContext';
import { useAudit } from '../context/AuditContext';
import { useToast } from './Toast';
import { Modal } from './Modal';
import { ConfirmDialog } from './ConfirmDialog';
import { OnboardingTour } from './OnboardingTour';
import { UserProfileModal } from '../features/profile/UserProfileModal';
import { LlmOnboardingModal } from '../features/profile/LlmOnboardingModal';
import { ChatWidget } from '../features/chat/ChatWidget';

const DocsView = lazy(() => import('../features/docs/DocsView').then(m => ({ default: m.DocsView })));
const TokenUsageLayout = lazy(() => import('../features/observability/TokenUsageLayout').then(m => ({ default: m.TokenUsageLayout })));
const FindingDrawer = lazy(() => import('../features/remediation/FindingDrawer').then(m => ({ default: m.FindingDrawer })));
const FindingsView = lazy(() => import('../features/findings/FindingsView').then(m => ({ default: m.FindingsView })));

/**
 * ModalManager centralizes all overlay, dialog, modal, and drawer rendering.
 * Satisfies Single Responsibility Principle (SRP) by decoupling modal presentation
 * from the main App shell and views.
 */
export const ModalManager = memo(function ModalManager({ theme }) {
  const api = useApi();
  const toast = useToast();
  const auth = useAuth();
  const modals = useModals();
  const audit = useAudit();

  const {
    authSession, needsLlmOnboarding, handleLlmOnboardingComplete, logout,
  } = auth;

  const {
    activeModal, closeModal, confirmAction, closeConfirm,
    isTourOpen, closeTour, isViewingDocs, closeDocs,
    isViewingTokenUsage, closeObservability, isProfileModalOpen, closeProfile,
  } = modals;

  const {
    selectedFinding, handleCloseFindingDrawer, isAnalyzing, isPublishing, isLoadingPreview, isLoadingRun,
    awaitingApproval, approvalPreview, publication, activeRun, graphSteps,
    analyzeFinding, loadApprovalPreview, submitDecision, retry, isUploadScan,
    chat, submitChat, cancelStream, resume, threadId, discard,
    forgetConversation, forgetRepository, runs, handleSelectFinding,
    handleBulkAction, refreshReport, batchState, cancelBatch, isAnalyzingMap,
  } = audit;

  return (
    <>
      {/* Documentation Modal */}
      {isViewingDocs && (
        <Suspense fallback={null}>
          <DocsView api={api} theme={theme} onClose={closeDocs} />
        </Suspense>
      )}

      {/* Observability / Token Usage Modal */}
      {isViewingTokenUsage && (
        <Suspense fallback={null}>
          <TokenUsageLayout api={api} theme={theme} onClose={closeObservability} />
        </Suspense>
      )}

      {/* Remediation Finding Drawer */}
      {selectedFinding && (
        <Suspense fallback={null}>
          <FindingDrawer
            finding={selectedFinding}
            isAnalyzing={isAnalyzing}
            isPublishing={isPublishing}
            isLoadingPreview={isLoadingPreview}
            isLoadingRun={isLoadingRun}
            awaitingApproval={awaitingApproval}
            approvalPreview={approvalPreview}
            publication={publication}
            activeRun={activeRun}
            graphSteps={graphSteps}
            onClose={handleCloseFindingDrawer}
            onAnalyze={() => analyzeFinding(selectedFinding)}
            onLoadPreview={loadApprovalPreview}
            onDecision={submitDecision}
            onRetryPublish={retry}
            theme={theme}
            isUploadScan={isUploadScan}
          />
        </Suspense>
      )}

      {/* AI Assistant Chat Widget */}
      <ChatWidget
        chat={chat}
        onSubmit={submitChat}
        onCancel={cancelStream}
        activeRun={activeRun}
        publication={publication}
        onResume={() => publication?.approvedAt ? retry() : resume(threadId)}
        onDiscard={discard}
        onRetryPublish={retry}
        onForgetConversation={forgetConversation}
        onForgetRepository={forgetRepository}
      />

      {/* Findings Breakdown Modal */}
      <Modal isOpen={activeModal !== null} onClose={closeModal} title={activeModal?.title || 'Findings'}>
        {activeModal && (
          <Suspense fallback={null}>
            <FindingsView
              findings={activeModal.findings}
              runs={runs}
              onSelect={(finding) => {
                closeModal();
                handleSelectFinding(finding);
              }}
              onBulkAction={(action, ids) => {
                closeModal();
                handleBulkAction(action, ids);
              }}
              onRefresh={refreshReport}
              batchState={batchState}
              onCancelBatch={cancelBatch}
              isAnalyzingMap={isAnalyzingMap}
            />
          </Suspense>
        )}
      </Modal>

      {/* General Confirmation Dialog */}
      <ConfirmDialog
        isOpen={confirmAction !== null}
        onClose={closeConfirm}
        onConfirm={confirmAction?.action || (() => {})}
        title={confirmAction?.title}
        message={confirmAction?.message}
        confirmText={confirmAction?.confirmText}
        confirmStyle={confirmAction?.style}
      />

      {/* Onboarding Tour */}
      <OnboardingTour isOpen={isTourOpen} onClose={closeTour} />

      {/* User Profile & LLM Settings Modal */}
      <UserProfileModal
        isOpen={isProfileModalOpen}
        onClose={closeProfile}
        user={authSession?.user}
        api={api}
        toast={toast}
      />

      {/* Required LLM Onboarding Modal */}
      {needsLlmOnboarding && (
        <LlmOnboardingModal
          api={api}
          onComplete={handleLlmOnboardingComplete}
          onLogout={logout}
        />
      )}
    </>
  );
});
