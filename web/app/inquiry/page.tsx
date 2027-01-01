import type { Metadata } from "next";
import InquiryForm from "./inquiry-form";

export const metadata: Metadata = { title: "운영자에게 문의 | LOGH7" };

export default function Page() {
  return (
    <main className="portal">
      <section className="intro" aria-labelledby="page-title">
        <p className="brand"><span aria-hidden="true">✦</span> LOGH7</p>
        <p className="series">은하영웅전설 VII</p>
        <h1 id="page-title">운영자에게 문의</h1>
        <p className="lede">게임 계정을 확인한 뒤 문의를 접수합니다. 접수 시각, 서버 버전, 접수할 때 게임에 접속해 있었는지를 함께 저장합니다. 이 화면에서 답장은 받을 수 없습니다.</p>
        <a className="portal-link" href="/">게임 계정 만들기</a>
      </section>
      <section className="panel" aria-label="문의 양식">
        <InquiryForm />
      </section>
    </main>
  );
}
