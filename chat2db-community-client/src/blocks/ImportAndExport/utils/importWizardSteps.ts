export type ImportWizardStepKey = 'file' | 'format' | 'mapping' | 'confirm';

export const IMPORT_WIZARD_STEPS: ImportWizardStepKey[] = [
  'file',
  'format',
  'mapping',
  'confirm',
];

export const IMPORT_WIZARD_LAST_STEP = IMPORT_WIZARD_STEPS.length - 1;

export const IMPORT_WIZARD_FORMAT_STEP = 1;

export const IMPORT_PREVIEW_AUTO_LOAD_DELAY_MS = 300;

export type ImportWizardPreviewStatus = 'idle' | 'loading' | 'loaded' | 'failed';

export interface ImportWizardGateState {
  fileSelected: boolean;
  previewRequired: boolean;
  previewStatus: ImportWizardPreviewStatus;
  mappingValid?: boolean;
}

export interface ImportPreviewAttempt {
  attemptedKey?: string;
  currentPreviewKey: string;
}

const IMPORT_WIZARD_STEP_TITLE_KEYS = {
  file: 'workspace.importExport.wizard.stepFile',
  format: 'workspace.importExport.wizard.stepFormat',
  mapping: 'workspace.importExport.wizard.stepMapping',
  confirm: 'workspace.importExport.wizard.stepConfirm',
} as const;

export type ImportWizardStepTitleKey =
  | (typeof IMPORT_WIZARD_STEP_TITLE_KEYS)[ImportWizardStepKey]
  | 'workspace.importExport.wizard.stepSqlConfirm';

export const getImportWizardStepTitleKey = (step: number, isSql = false): ImportWizardStepTitleKey | null => {
  if (isSql && step === IMPORT_WIZARD_LAST_STEP) return 'workspace.importExport.wizard.stepSqlConfirm';
  const stepKey = IMPORT_WIZARD_STEPS[step];
  return stepKey ? IMPORT_WIZARD_STEP_TITLE_KEYS[stepKey] : null;
};

export const getImportWizardNextStep = (step: number, isSql = false): number =>
  isSql ? IMPORT_WIZARD_LAST_STEP : Math.min(step + 1, IMPORT_WIZARD_LAST_STEP);

export const getImportWizardPreviousStep = (step: number, isSql = false): number =>
  isSql ? 0 : Math.max(0, step - 1);

export const isImportWizardLastStep = (step: number): boolean => step >= IMPORT_WIZARD_LAST_STEP;

export const canAdvanceImportWizard = (step: number, state: ImportWizardGateState): boolean => {
  switch (step) {
    case 0:
      return state.fileSelected;
    case 1:
      return !state.previewRequired || state.previewStatus === 'loaded';
    case 2:
      return !state.previewRequired || state.mappingValid === true;
    default:
      return true;
  }
};

export const canPressImportWizardNext = (step: number, state: ImportWizardGateState): boolean => {
  if (step === IMPORT_WIZARD_FORMAT_STEP && state.previewRequired && state.previewStatus === 'failed') {
    return true;
  }
  return canAdvanceImportWizard(step, state);
};

export const shouldLoadImportPreviewOnAdvance = (step: number, state: ImportWizardGateState): boolean =>
  step === IMPORT_WIZARD_FORMAT_STEP && state.previewRequired && state.previewStatus !== 'loaded';

export const shouldAutoLoadImportPreview = (
  step: number,
  state: ImportWizardGateState,
  attempt: ImportPreviewAttempt,
): boolean =>
  step === IMPORT_WIZARD_FORMAT_STEP &&
  state.previewRequired &&
  state.previewStatus !== 'loading' &&
  state.previewStatus !== 'loaded' &&
  attempt.attemptedKey !== attempt.currentPreviewKey;
