import React, { useState, useEffect } from "react";
import { useParams, useSearchParams, Link } from "react-router-dom";
import PasscodeVerificationView from "../../components/meeting/PasscodeVerificationView";
import { getPublicShareMetadata, verifyPublicSharePasscode } from "../../services/shareService";
import { ShareIcon } from "../../components/common/icons";

export default function GuestMeetingPage() {
  const { id } = useParams();
  const [searchParams] = useSearchParams();
  const shareToken = searchParams.get("token")?.trim() || "";
  const [meeting, setMeeting] = useState(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState("");
  const [copied, setCopied] = useState(false);
  const [isPasscodeRequired, setIsPasscodeRequired] = useState(false);
  const [isUnlocked, setIsUnlocked] = useState(false);
  const [passcodeVerifying, setPasscodeVerifying] = useState(false);
  const [passcodeError, setPasscodeError] = useState("");

  useEffect(() => {
    let active = true;
    setMeeting(null);
    setIsUnlocked(false);
    setIsPasscodeRequired(false);
    setError("");

    if (!id || !shareToken) {
      setError("Liên kết chia sẻ thiếu token hoặc không hợp lệ.");
      setLoading(false);
      return () => { active = false; };
    }

    setLoading(true);
    getPublicShareMetadata(shareToken)
      .then((metadata) => {
        if (!active) return;
        if (metadata?.meetingId !== id) throw new Error("Liên kết không khớp cuộc họp.");
        setMeeting(metadata);
        setIsUnlocked(true);
      })
      .catch((requestError) => {
        if (!active) return;
        if (requestError?.cause?.response?.status === 404) {
          // Backend intentionally uses the same response for protected and invalid links.
          setIsPasscodeRequired(true);
        } else {
          setError("Không thể xác minh liên kết chia sẻ. Vui lòng thử lại sau.");
        }
      })
      .finally(() => { if (active) setLoading(false); });

    return () => { active = false; };
  }, [id, shareToken]);

  const handleVerifyPasscode = async (inputCode) => {
    if (!shareToken || passcodeVerifying) return;
    setPasscodeVerifying(true);
    setPasscodeError("");
    try {
      const grant = await verifyPublicSharePasscode(shareToken, inputCode);
      const accessToken = grant?.accessToken;
      if (!accessToken) throw new Error("Backend không cấp guest access token.");
      const metadata = await getPublicShareMetadata(shareToken, accessToken);
      if (metadata?.meetingId !== id) throw new Error("Liên kết không khớp cuộc họp.");
      setMeeting(metadata);
      setIsUnlocked(true);
    } catch (requestError) {
      const status = requestError?.cause?.response?.status;
      setPasscodeError(status === 429
        ? "Đã vượt quá số lần thử. Vui lòng đợi trước khi thử lại."
        : "Mật mã không hợp lệ hoặc liên kết không còn khả dụng.");
    } finally {
      setPasscodeVerifying(false);
    }
  };

  const handleCopyLink = async () => {
    try {
      await navigator.clipboard.writeText(window.location.href);
      setCopied(true);
      setTimeout(() => setCopied(false), 2000);
    } catch {}
  };

  if (isPasscodeRequired && !isUnlocked) {
    return (
      <PasscodeVerificationView
        meetingTitle={meeting?.fileName || meeting?.title || "Nội dung cuộc họp được chia sẻ"}
        onVerify={handleVerifyPasscode}
        verifying={passcodeVerifying}
        error={passcodeError}
      />
    );
  }

  const fileName = meeting?.title || "Cuộc họp chia sẻ";

  return (
    <div className="min-h-screen bg-[#070b14] text-slate-100 flex flex-col font-sans select-none">
      <header className="h-16 px-4 md:px-8 border-b border-[#1b2640] bg-[#090f1e]/90 backdrop-blur-md flex items-center justify-between shrink-0 sticky top-0 z-40">
        <div className="flex items-center gap-3.5 min-w-0">
          <Link
            to="/login"
            className="flex items-center gap-2 group transition"
            title="Về trang chủ SmartRec"
          >
            <div className="w-8 h-8 rounded-lg bg-gradient-to-tr from-blue-600 to-indigo-500 flex items-center justify-center text-white font-black text-sm shadow-md shadow-blue-500/20 group-hover:scale-105 transition">
              S
            </div>
            <span className="font-bold text-white tracking-tight hidden sm:inline-block">
              SmartRec
            </span>
          </Link>

          <div className="h-4 w-[1px] bg-slate-700 hidden sm:block"></div>

          <div className="flex items-center gap-2 min-w-0">
            <h1
              className="text-sm md:text-base font-bold text-white tracking-wide truncate max-w-xs md:max-w-md lg:max-w-xl"
              title={fileName}
            >
              {fileName}
            </h1>
            <span className="inline-flex items-center gap-1 px-2.5 py-0.5 rounded-full text-[11px] font-semibold bg-emerald-500/10 text-emerald-400 border border-emerald-500/20 shrink-0">
              <span className="w-1.5 h-1.5 rounded-full bg-emerald-400"></span>
              Chỉ xem
            </span>
          </div>
        </div>

        <div className="flex items-center gap-2.5 shrink-0">
          <button
            type="button"
            onClick={handleCopyLink}
            className="flex items-center gap-1.5 px-3 py-1.5 rounded-lg border border-slate-700 bg-slate-800/80 hover:bg-slate-700 text-xs font-semibold text-slate-200 transition"
          >
            <ShareIcon className="w-3.5 h-3.5" />
            <span className="hidden sm:inline">{copied ? "Đã chép link" : "Chia sẻ"}</span>
          </button>

          <Link
            to="/login"
            className="px-3.5 py-1.5 rounded-lg border border-slate-700 text-xs font-semibold text-slate-300 hover:text-white hover:bg-slate-800 transition hidden sm:inline-block"
          >
            Đăng nhập
          </Link>

          <Link
            to="/register"
            className="px-3.5 py-1.5 rounded-lg text-xs font-semibold text-white bg-blue-600 hover:bg-blue-500 transition shadow-sm"
          >
            Dùng thử miễn phí
          </Link>
        </div>
      </header>

      <main className="flex-1 p-4 md:p-6 max-w-[1700px] w-full mx-auto">
        {loading ? (
          <div className="h-[60vh] flex flex-col items-center justify-center gap-3 text-slate-400">
            <div className="w-8 h-8 border-2 border-blue-500 border-t-transparent rounded-full animate-spin"></div>
            <p className="text-sm font-medium">Đang tải cuộc họp...</p>
          </div>
        ) : error ? (
          <div className="h-[60vh] flex flex-col items-center justify-center gap-3 text-center p-6">
            <div className="w-12 h-12 rounded-full bg-red-500/10 border border-red-500/20 flex items-center justify-center text-red-400">
              <svg width="24" height="24" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2">
                <circle cx="12" cy="12" r="10" />
                <line x1="12" y1="8" x2="12" y2="12" />
                <line x1="12" y1="16" x2="12.01" y2="16" />
              </svg>
            </div>
            <p className="text-base font-bold text-white">{error}</p>
            <Link
              to="/login"
              className="mt-2 px-4 py-2 rounded-lg bg-blue-600 hover:bg-blue-500 text-xs font-semibold text-white transition"
            >
              Về trang đăng nhập
            </Link>
          </div>
        ) : (
          <div className="w-full min-w-0 max-w-3xl mx-auto pb-6">
            <section className="rounded-2xl border border-[#1b2640] bg-[#0c1324] p-5 md:p-7 space-y-4">
              <div className="flex items-center justify-between gap-3 flex-wrap">
                <h2 className="text-sm font-bold text-white">Thông tin chia sẻ</h2>
                <span className="text-[11px] px-2.5 py-1 rounded-full bg-emerald-500/10 text-emerald-300 border border-emerald-500/20">
                  Metadata được Backend xác minh
                </span>
              </div>
              <dl className="grid grid-cols-1 sm:grid-cols-2 gap-3 text-xs">
                <div className="rounded-xl border border-[#1b2640] bg-[#090f1d] p-3">
                  <dt className="text-slate-400">Cuộc họp</dt>
                  <dd className="mt-1 text-slate-100 font-semibold break-words">{fileName}</dd>
                </div>
                <div className="rounded-xl border border-[#1b2640] bg-[#090f1d] p-3">
                  <dt className="text-slate-400">Trạng thái</dt>
                  <dd className="mt-1 text-slate-100 font-semibold">{meeting?.status || "Không rõ"}</dd>
                </div>
                {meeting?.createdAt && (
                  <div className="rounded-xl border border-[#1b2640] bg-[#090f1d] p-3 sm:col-span-2">
                    <dt className="text-slate-400">Ngày tạo</dt>
                    <dd className="mt-1 text-slate-100 font-semibold">
                      {new Date(meeting.createdAt).toLocaleString()}
                    </dd>
                  </div>
                )}
              </dl>
              <div className="rounded-xl border border-amber-500/25 bg-amber-500/5 p-3 text-xs text-amber-100/90 leading-relaxed">
                Backend hiện chỉ cung cấp metadata cho public share. API phát nội dung media, transcript và kết quả AI cho guest chưa có; trang này không dùng dữ liệu mẫu hoặc phiên đăng nhập của chủ sở hữu để giả lập nội dung.
              </div>
            </section>
          </div>
        )}
      </main>
    </div>
  );
}
