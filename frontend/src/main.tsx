import { type FormEvent, useCallback, useEffect, useRef, useState } from "react";
import { createRoot } from "react-dom/client";
import "./style.css";

interface Participant {
  senderId: string;
  sender: string;
}

interface Message extends Participant {
  id: number;
  time: number;
  text?: string;
  fileId?: string;
  filename?: string;
  size?: number;
  image?: boolean;
}

interface RoomUpdate {
  messages: Message[];
  nameRevision: number;
  senderNames: Record<string, string>;
}

class ApiError extends Error {
  constructor(
    public status: number,
    message: string,
  ) {
    super(message);
  }
}

async function api<T>(path: string, options?: RequestInit): Promise<T> {
  const response = await fetch(path, options);
  if (!response.ok) {
    const data = await response.json().catch(() => ({}));
    throw new ApiError(response.status, data.error ?? "房间暂时不可用");
  }
  return response.json();
}

function post<T>(path: string, data: Record<string, string>): Promise<T> {
  return api(path, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(data),
  });
}

function errorText(error: unknown): string {
  return error instanceof ApiError ? error.message : "连接失败，请检查是否还在同一个局域网";
}

function fileSize(size: number): string {
  if (size < 1024) return `${size} B`;
  if (size < 1024 * 1024) return `${(size / 1024).toFixed(1)} KB`;
  if (size < 1024 * 1024 * 1024) return `${(size / (1024 * 1024)).toFixed(1)} MB`;
  return `${(size / (1024 * 1024 * 1024)).toFixed(1)} GB`;
}

const initial = new URLSearchParams(location.hash.slice(1));
if (location.hash) history.replaceState(null, "", location.pathname + location.search);
const formatTime = new Intl.DateTimeFormat("zh-CN", { hour: "2-digit", minute: "2-digit" });

function App() {
  const [participant, setParticipant] = useState<Participant | null>(null);
  const [busy, setBusy] = useState(true);
  const [error, setError] = useState("");
  const expire = useCallback(() => {
    setParticipant(null);
    setError("连接已失效，请重新加入房间");
  }, []);

  const join = useCallback(async () => {
    setBusy(true);
    setError("");
    try {
      const current = await api<Participant>("/api/session").catch((failure) => {
        if (!(failure instanceof ApiError && failure.status === 401)) throw failure;
        return post<Participant>("/api/join", { name: initial.get("name") ?? "" });
      });
      setParticipant(current);
    } catch (failure) {
      setError(errorText(failure));
    } finally {
      setBusy(false);
    }
  }, []);

  useEffect(() => {
    void join();
  }, [join]);

  return (
    <main className="shell">
      <header className="top">
        <div className="brand-mark" aria-hidden="true" />
        <h1>开黑</h1>
        <div className="top-actions">
          <span className="network">
            <i /> 同一局域网
          </span>
          {participant && (
            <a
              className="release-link"
              href="https://github.com/pkulijing/kaihei/releases"
              target="_blank"
              rel="noopener noreferrer"
            >
              下载 APK
            </a>
          )}
        </div>
      </header>
      {participant ? (
        <Room
          participant={participant}
          onRename={(updated) => {
            setParticipant((current) =>
              current?.senderId === updated.senderId ? updated : current,
            );
          }}
          onLeave={() => {
            setParticipant(null);
            setError("");
          }}
          onExpired={expire}
        />
      ) : (
        <section className="entry">
          <div className="join-panel">
            <h2>{busy ? "正在加入房间…" : "加入房间"}</h2>
            {error && (
              <p className="error" role="alert">
                {error}
              </p>
            )}
            {!busy && (
              <button type="button" onClick={join}>
                重新加入
              </button>
            )}
          </div>
        </section>
      )}
    </main>
  );
}

function Room({
  participant,
  onRename,
  onLeave,
  onExpired,
}: {
  participant: Participant;
  onRename: (participant: Participant) => void;
  onLeave: () => void;
  onExpired: () => void;
}) {
  const [messages, setMessages] = useState<Message[]>([]);
  const [senderNames, setSenderNames] = useState<Record<string, string>>({});
  const [connection, setConnection] = useState("正在连接");
  const [draft, setDraft] = useState("");
  const draftVersion = useRef(0);
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);
  const [nickname, setNickname] = useState<string | null>(null);
  const [progress, setProgress] = useState<number | null>(null);
  const timeline = useRef<HTMLDivElement>(null);
  const input = useRef<HTMLInputElement>(null);
  const shouldScroll = useRef(true);
  const upload = useRef<XMLHttpRequest | null>(null);

  useEffect(() => {
    let cursor = 0;
    let nameRevision = 0;
    let timer: number;
    const controller = new AbortController();
    async function poll() {
      let delay = 1100;
      try {
        const data = await api<RoomUpdate>(
          `/api/messages?after=${cursor}&namesAfter=${nameRevision}`,
          { signal: controller.signal },
        );
        if (controller.signal.aborted) return;
        setConnection("已连接");
        if (data.nameRevision !== nameRevision) {
          nameRevision = data.nameRevision;
          setSenderNames((previous) => ({ ...previous, ...data.senderNames }));
        }
        const last = data.messages.at(-1);
        if (last) {
          const list = timeline.current;
          shouldScroll.current =
            !list || list.scrollHeight - list.scrollTop - list.clientHeight < 90;
          cursor = last.id;
          setMessages((old) => [...old, ...data.messages]);
          if (data.messages.length === 100) delay = 0;
        }
      } catch (failure) {
        if (controller.signal.aborted) return;
        if (failure instanceof ApiError && (failure.status === 401 || failure.status === 410)) {
          onExpired();
          return;
        }
        setConnection("连接中断，正在重试");
        delay = 2500;
      }
      if (!controller.signal.aborted) timer = window.setTimeout(poll, delay);
    }
    void poll();
    return () => {
      controller.abort();
      clearTimeout(timer);
      upload.current?.abort();
    };
  }, [onExpired]);

  useEffect(() => {
    if (messages.length && shouldScroll.current && timeline.current) {
      timeline.current.scrollTop = timeline.current.scrollHeight;
    }
  }, [messages]);

  async function sendText(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const text = draft.trim();
    const version = draftVersion.current;
    if (!text) return;
    setBusy(true);
    setError("");
    try {
      await post("/api/messages", { text });
      if (draftVersion.current === version) setDraft("");
    } catch (failure) {
      setError(errorText(failure));
    } finally {
      setBusy(false);
    }
  }

  async function rename(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const name = nickname?.trim();
    if (!name || busy) return;
    setBusy(true);
    setError("");
    try {
      onRename(await post<Participant>("/api/session", { name }));
      setNickname(null);
    } catch (failure) {
      setError(errorText(failure));
    } finally {
      setBusy(false);
    }
  }

  async function leave() {
    setBusy(true);
    setError("");
    try {
      await post("/api/leave", {});
      onLeave();
    } catch (failure) {
      if (failure instanceof ApiError && failure.status === 401) onLeave();
      else setError(errorText(failure));
    } finally {
      setBusy(false);
    }
  }

  async function sendFiles(files: File[]) {
    setBusy(true);
    setError("");
    const failed: string[] = [];
    for (const file of files) {
      try {
        await new Promise<void>((resolve, reject) => {
          const request = new XMLHttpRequest();
          upload.current = request;
          request.open("POST", "/api/files");
          request.setRequestHeader("X-Filename", encodeURIComponent(file.name));
          request.upload.onprogress = (event) => {
            if (event.lengthComputable && event.total > 0) {
              setProgress(Math.min(100, Math.round((100 * event.loaded) / event.total)));
            }
          };
          request.onload = () => {
            if (request.status === 201) {
              resolve();
              return;
            }
            let message = "上传失败";
            try {
              const data = JSON.parse(request.responseText) as { error?: unknown };
              if (typeof data.error === "string" && data.error) message = data.error;
            } catch {
              // Keep the default fallback message when the error response is not JSON.
            }
            reject(new ApiError(request.status, message));
          };
          request.onerror = () => reject(new Error("网络中断"));
          request.onabort = () => reject(new DOMException("上传中止", "AbortError"));
          setProgress(0);
          request.send(file);
        });
      } catch (failure) {
        if (failure instanceof DOMException && failure.name === "AbortError") return;
        failed.push(
          failure instanceof ApiError
            ? `${file.name}：${failure.message}`
            : `${file.name} 上传失败`,
        );
      } finally {
        upload.current = null;
      }
    }
    setProgress(null);
    setBusy(false);
    if (failed.length) setError(failed.join("；"));
  }

  return (
    <section className="room" aria-label="房间">
      <header className="room-header">
        <div>
          <strong>{participant.sender}</strong>
          <span role="status">{connection}</span>
        </div>
        <div className="room-actions">
          {nickname === null && (
            <button
              type="button"
              className="quiet"
              onClick={() => setNickname(participant.sender)}
              disabled={busy}
            >
              改昵称
            </button>
          )}
          <button type="button" className="quiet" onClick={leave} disabled={busy}>
            离开
          </button>
        </div>
      </header>
      {nickname !== null && (
        <form className="nickname-editor" onSubmit={rename}>
          <label htmlFor="nickname">昵称</label>
          <input
            id="nickname"
            maxLength={32}
            value={nickname}
            disabled={busy}
            onChange={(event) => setNickname(event.target.value)}
            required
          />
          <button type="submit" disabled={busy || !nickname.trim()}>
            保存
          </button>
          <button type="button" className="quiet" onClick={() => setNickname(null)} disabled={busy}>
            取消
          </button>
        </form>
      )}
      <div className="timeline" ref={timeline} role="log" aria-label="房间消息">
        {messages.length === 0 && <p className="empty">发条消息，或选一个文件。</p>}
        {messages.map((message) => (
          <article
            key={message.id}
            className={message.senderId === participant.senderId ? "mine" : ""}
          >
            <div className="message-meta">
              {message.senderId === participant.senderId
                ? "我"
                : (senderNames[message.senderId] ?? message.sender)}
              <time dateTime={new Date(message.time).toISOString()}>
                {formatTime.format(message.time)}
              </time>
            </div>
            {message.fileId ? (
              <div className="file">
                {message.image && (
                  <img
                    className="preview"
                    src={`/api/files/${message.fileId}?inline`}
                    alt={message.filename}
                    loading="lazy"
                  />
                )}
                <a href={`/api/files/${message.fileId}`} download={message.filename}>
                  <span>
                    {message.filename}
                    <small>{fileSize(message.size ?? 0)}</small>
                  </span>
                  <span>下载 ↓</span>
                </a>
              </div>
            ) : (
              <p className="bubble">{message.text}</p>
            )}
          </article>
        ))}
      </div>
      <div className="composer">
        {error && (
          <p className="error" role="alert">
            {error}
          </p>
        )}
        {progress !== null && (
          <div className="progress" role="status">
            上传 {progress}% <progress value={progress} max={100} />
          </div>
        )}
        <form onSubmit={sendText}>
          <input
            type="file"
            multiple
            hidden
            ref={input}
            onChange={(event) => {
              const files = Array.from(event.target.files ?? []);
              event.target.value = "";
              if (files.length) void sendFiles(files);
            }}
          />
          <button
            type="button"
            className="quiet"
            disabled={busy}
            onClick={() => input.current?.click()}
          >
            添加文件
          </button>
          <textarea
            aria-label="消息"
            rows={1}
            maxLength={4000}
            placeholder="输入消息…"
            value={draft}
            onChange={(event) => {
              draftVersion.current += 1;
              setDraft(event.target.value);
            }}
            onKeyDown={(event) => {
              if (event.key === "Enter" && !event.shiftKey && !event.nativeEvent.isComposing) {
                event.preventDefault();
                if (!busy && draft.trim()) event.currentTarget.form?.requestSubmit();
              }
            }}
          />
          <button type="submit" disabled={busy || !draft.trim()}>
            发送 ↑
          </button>
        </form>
      </div>
    </section>
  );
}

const root = document.getElementById("root");
if (root) createRoot(root).render(<App />);
