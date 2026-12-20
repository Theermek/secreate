import type { TaskContent, TaskKind } from '../api/client';

export interface FormContent {
  kind: TaskKind | '';
  subject: string;
  description: string;
  dueDate: string;
}

export interface Draft {
  /** Ключ формы: повтор с ним не создаёт второе задание. */
  key: string;
  content: FormContent;
  /** Форма отправлялась, чем кончилось — неизвестно. */
  unconfirmed: boolean;
}

/**
 * `sessionStorage` переживает перезагрузку, но у каждой вкладки свой: общий ключ
 * склеил бы два одинаковых поручения из двух вкладок в одно. Логин в имени не даёт
 * показать черновик следующему пользователю.
 */
function storageKey(login: string, correctsTaskId: string | undefined) {
  return `draft:${login}:${correctsTaskId ?? 'new'}`;
}

export function saveDraft(
  login: string,
  correctsTaskId: string | undefined,
  draft: Draft,
): void {
  sessionStorage.setItem(
    storageKey(login, correctsTaskId),
    JSON.stringify(draft),
  );
}

export function removeDraft(
  login: string,
  correctsTaskId: string | undefined,
): void {
  sessionStorage.removeItem(storageKey(login, correctsTaskId));
}

/** Сохранённый черновик или новый; новый сразу сохраняется вместе с ключом. */
export function openDraft(
  login: string,
  corrects: { id: string; content: TaskContent } | undefined,
): Draft {
  const saved = sessionStorage.getItem(storageKey(login, corrects?.id));
  if (saved) return JSON.parse(saved);
  const draft: Draft = {
    key: crypto.randomUUID(),
    content: {
      kind: corrects?.content.kind ?? '',
      subject: corrects?.content.subject ?? '',
      description: corrects?.content.description ?? '',
      dueDate: corrects?.content.dueDate ?? '',
    },
    unconfirmed: false,
  };
  saveDraft(login, corrects?.id, draft);
  return draft;
}
