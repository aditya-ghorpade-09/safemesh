import { useEffect, useId, useRef } from "react";
import { AlertTriangle, Phone, ShieldCheck } from "lucide-react";

export interface ConfirmDialogRequest {
  title: string;
  description: string;
  confirmLabel: string;
  tone: "primary" | "danger" | "success";
  detailSummary?: string;
}

interface ConfirmActionDialogProps {
  request: ConfirmDialogRequest | null;
  isBusy: boolean;
  onCancel: () => void;
  onConfirm: () => void;
}

export function ConfirmActionDialog({
  request,
  isBusy,
  onCancel,
  onConfirm,
}: ConfirmActionDialogProps) {
  const dialogRef = useRef<HTMLDialogElement | null>(null);
  const titleId = useId();

  useEffect(() => {
    const dialog = dialogRef.current;
    if (!dialog) return;

    if (request) {
      if (!dialog.open) {
        dialog.showModal();
      }
    } else if (dialog.open) {
      dialog.close();
    }
  }, [request]);

  if (!request) {
    return <dialog ref={dialogRef} aria-labelledby={titleId} className="hidden" />;
  }

  const confirmStyle =
    request.tone === "danger"
      ? "bg-red-600 hover:bg-red-500 text-white"
      : request.tone === "success"
      ? "bg-emerald-600 hover:bg-emerald-500 text-white"
      : "bg-blue-600 hover:bg-blue-500 text-white";

  const Icon =
    request.tone === "danger"
      ? AlertTriangle
      : request.tone === "success"
      ? ShieldCheck
      : Phone;

  const iconTint =
    request.tone === "danger"
      ? "bg-red-500/15 text-red-400 border-red-500/30"
      : request.tone === "success"
      ? "bg-emerald-500/15 text-emerald-400 border-emerald-500/30"
      : "bg-blue-500/15 text-blue-400 border-blue-500/30";

  return (
    <dialog
      ref={dialogRef}
      aria-labelledby={titleId}
      onCancel={(e) => {
        e.preventDefault();
        if (!isBusy) onCancel();
      }}
      className="m-auto w-[min(92vw,28rem)] rounded-xl border border-slate-700 bg-[#111A2C] p-6 text-slate-100 shadow-2xl"
    >
      <div className="flex items-start gap-3.5">
        <div className={`h-10 w-10 rounded-lg border flex items-center justify-center shrink-0 ${iconTint}`}>
          <Icon className="h-5 w-5" aria-hidden="true" />
        </div>
        <div className="min-w-0 flex-1">
          <h1 id={titleId} className="text-base font-semibold text-slate-100">
            {request.title}
          </h1>
          <p className="mt-1.5 text-sm text-slate-300 leading-relaxed">{request.description}</p>
          {request.detailSummary && (
            <p className="mt-2.5 rounded-lg border border-slate-800 bg-[#0D1526] px-3 py-2 text-xs font-mono text-slate-300 break-all">
              {request.detailSummary}
            </p>
          )}
        </div>
      </div>

      <div className="mt-6 flex flex-wrap justify-end gap-2.5">
        <button
          type="button"
          autoFocus
          disabled={isBusy}
          onClick={onCancel}
          className="min-h-10 rounded-lg border border-slate-700 bg-[#172338] px-4 py-2 text-xs font-semibold text-slate-200 hover:bg-slate-800 disabled:opacity-50"
        >
          Keep Open
        </button>
        <button
          type="button"
          disabled={isBusy}
          onClick={onConfirm}
          className={`min-h-10 rounded-lg px-4 py-2 text-xs font-semibold transition-colors disabled:opacity-50 ${confirmStyle}`}
        >
          {isBusy ? "Processing..." : request.confirmLabel}
        </button>
      </div>
    </dialog>
  );
}
