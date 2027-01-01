"use client";

import { useEffect, useRef, useState, useSyncExternalStore } from "react";
import type { FormEvent } from "react";

// Server render and hydration see false; the client snapshot flips it once React handlers are attached.
const noSubscription = () => () => {};

type Field = "account" | "password" | "category" | "body" | "launcherError";
type Result = { kind: "idle" | "pending" } | { kind: "received"; id: string } |
  { kind: "error"; message: string; field?: Field };

const maxText = 1000;
const categories = [["connection", "접속"], ["play", "플레이"], ["report", "신고"], ["other", "기타"]] as const;
const invalidCredentials = "게임 아이디 또는 비밀번호를 확인해 주세요.";
const badBody = `문의 내용을 1~${maxText}자로 입력해 주세요.`;
const badLauncherError = `런처 오류 문구는 ${maxText}자까지 붙여 넣을 수 있습니다.`;
const unavailable = "접수 결과를 확인하지 못했습니다. 잠시 뒤 다시 시도해 주세요.";

export default function InquiryForm() {
  const [result, setResult] = useState<Result>({ kind: "idle" });
  const hydrated = useSyncExternalStore(noSubscription, () => true, () => false);
  const form = useRef<HTMLFormElement>(null);
  const successTitle = useRef<HTMLHeadingElement>(null);
  const error = result.kind === "error" ? result : null;
  const pending = result.kind === "pending";

  useEffect(() => {
    if (result.kind === "received") successTitle.current?.focus();
    if (error?.field) (form.current?.elements.namedItem(error.field) as HTMLElement | null)?.focus();
  }, [result, error]);

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (pending) return;
    const data = new FormData(event.currentTarget);
    const text = (name: Field) => String(data.get(name) ?? "");
    const values = { account: text("account"), password: text("password"), category: text("category"),
      body: text("body").trim(), launcherError: text("launcherError").trim() };
    if (!/^[A-Za-z0-9._-]{1,30}$/.test(values.account)) {
      setResult({ kind: "error", field: "account", message: "영문, 숫자, 마침표(.), 밑줄(_), 하이픈(-)으로 1~30자를 입력해 주세요." });
      return;
    }
    if (!/^[!-~]{1,10}$/.test(values.password)) {
      setResult({ kind: "error", field: "password", message: invalidCredentials });
      return;
    }
    if (!values.body || values.body.length > maxText) {
      setResult({ kind: "error", field: "body", message: badBody });
      return;
    }

    setResult({ kind: "pending" });
    try {
      const response = await fetch("/api/inquiry", {
        method: "POST",
        body: new URLSearchParams(values),
        signal: AbortSignal.timeout(10000),
      });
      const code = await response.text();
      const received = response.status === 201 ? /^received:(\d{1,18})$/.exec(code) : null;
      if (received) {
        setResult({ kind: "received", id: received[1] });
        return;
      }
      switch (code) {
        case "invalid_credentials": setResult({ kind: "error", field: "password", message: invalidCredentials }); break;
        case "invalid_body": setResult({ kind: "error", field: "body", message: badBody }); break;
        case "invalid_launcher_error": setResult({ kind: "error", field: "launcherError", message: badLauncherError }); break;
        case "too_many_open": setResult({ kind: "error", message: "아직 처리하지 않은 문의가 많아 더 접수할 수 없습니다. 먼저 보낸 문의가 처리된 뒤 다시 보내 주세요." }); break;
        case "full": setResult({ kind: "error", message: "문의함이 가득 차 접수하지 못했습니다. 나중에 다시 보내 주세요." }); break;
        case "retry_later": setResult({ kind: "error", message: "시도 횟수가 너무 많습니다. 1분 뒤에 다시 시도해 주세요." }); break;
        case "forbidden": setResult({ kind: "error", message: "이 주소에서는 처리할 수 없습니다. 운영자가 안내한 주소로 다시 접속해 주세요." }); break;
        default: setResult({ kind: "error", message: unavailable });
      }
    } catch {
      setResult({ kind: "error", message: unavailable });
    }
  }

  if (result.kind === "received") {
    return (
      <div className="success">
        <p className="success-mark" aria-hidden="true">✓</p>
        <h2 ref={successTitle} tabIndex={-1}>문의를 접수했습니다</h2>
        <p>문의 번호는 {result.id}번입니다.</p>
      </div>
    );
  }

  const clear = (name: Field) => () => { if (error?.field === name) setResult({ kind: "idle" }); };
  const control = (name: Field, hint = false) => ({
    id: name, name, disabled: !hydrated, onChange: clear(name),
    "aria-invalid": error?.field === name || undefined,
    "aria-describedby": [error?.field === name && `${name}-error`, hint && `${name}-hint`].filter(Boolean).join(" ") || undefined,
  });
  const message = (name: Field) => error?.field === name &&
    <p id={`${name}-error`} className="error" role="alert">{error.message}</p>;

  return (
    <>
      <p className="sr-only" role="status">{pending ? "문의를 보내는 중입니다." : ""}</p>
      <form ref={form} method="post" onSubmit={submit} noValidate aria-labelledby="inquiry-form-title">
        <h2 id="inquiry-form-title">문의 보내기</h2>
        <div className="field">
          <label htmlFor="account">게임 아이디</label>
          <input {...control("account")} type="text" autoComplete="username" required readOnly={pending} autoCapitalize="none" spellCheck={false} />
          {message("account")}
        </div>
        <div className="field">
          <label htmlFor="password">비밀번호</label>
          <input {...control("password", true)} type="password" autoComplete="current-password" required readOnly={pending} />
          {message("password")}
          <p id="password-hint" className="hint">본인 확인에만 쓰고 저장하지 않습니다.</p>
        </div>
        <div className="field">
          <label htmlFor="category">분류</label>
          <select {...control("category")} defaultValue="connection">
            {categories.map(([value, label]) => <option key={value} value={value}>{label}</option>)}
          </select>
        </div>
        <div className="field">
          <label htmlFor="body">문의 내용</label>
          <textarea {...control("body", true)} rows={6} maxLength={maxText} required readOnly={pending} />
          {message("body")}
          <p id="body-hint" className="hint">{maxText}자까지 · 비밀번호나 개인 정보는 적지 마세요.</p>
        </div>
        <div className="field">
          <label htmlFor="launcherError">런처 오류 문구 (선택)</label>
          <textarea {...control("launcherError", true)} rows={3} maxLength={maxText} readOnly={pending} spellCheck={false} />
          {message("launcherError")}
          <p id="launcherError-hint" className="hint">런처에 나온 오류를 그대로 붙여 넣으면 원인을 찾는 데 도움이 됩니다.</p>
        </div>
        {error && !error.field && <p className="error" role="alert">{error.message}</p>}
        <button type="submit" className="submit" disabled={!hydrated} aria-disabled={pending || undefined}>
          {pending ? "보내는 중…" : "문의 보내기"}
        </button>
        <noscript><p className="error">이 양식을 사용하려면 브라우저에서 자바스크립트를 켜고 새로고침해 주세요.</p></noscript>
      </form>
    </>
  );
}
