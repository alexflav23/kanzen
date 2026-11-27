import * as stylex from "@stylexjs/stylex";
import { useRef, useState, type ReactNode } from "react";
import { Link, useNavigate, useParams } from "react-router-dom";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { colors, radius } from "../styles/tokens.stylex";
import { Card, CardHeader, CardTitle, CardRow } from "../components/Card";
import { Pill, type PillTone } from "../components/Pill";
import { Alert, Calendar, Check, Documents as DocIcon, Lock, Plus, X } from "../components/icons";
import { MediaGallery } from "../components/MediaGallery";
import { AvatarSlot } from "../components/AvatarSlot";
import {
  addPersonOffboardingItem,
  completePersonOffboarding,
  daysUntil,
  getPerson,
  initiatePersonOffboarding,
  listPersonDocuments,
  listPersonLeave,
  listPersonOffboarding,
  removePersonPhoto,
  reviewPersonLeave,
  setPersonPhoto,
  submitPersonLeave,
  togglePersonOffboardingItem,
  uploadPersonDocument,
  type SubmitLeaveReq,
} from "../services/people";
import { listProperties } from "../services/properties";
import { useAuth } from "../state/AuthContext";
import { ColourPicker } from "../components/ColourPicker";
import { Loading, ErrorState } from "../components/states";

const styles = stylex.create({
  page: { maxWidth: "880px" },
  back: { display: "inline-flex", alignItems: "center", gap: "6px", border: 0, background: "transparent", color: colors.ink3, cursor: "pointer", fontSize: "13px", marginBottom: "16px" },
  head: { display: "flex", alignItems: "center", gap: "16px", marginBottom: "8px" },
  headActions: { marginLeft: "auto", display: "flex", gap: "8px", alignItems: "center", flexWrap: "wrap" },
  name: { fontSize: "26px", fontWeight: 600, letterSpacing: "-0.02em", color: colors.ink },
  sub: { color: colors.ink3, fontSize: "13.5px", marginTop: "3px" },
  pills: { display: "flex", gap: "6px", alignItems: "center", flexWrap: "wrap", marginBottom: "24px", marginTop: "12px" },
  section: { marginBottom: "20px" },
  kv: { display: "grid", gridTemplateColumns: "180px 1fr", rowGap: "12px", columnGap: "16px", padding: "18px 20px" },
  k: { fontSize: "12.5px", color: colors.ink3 },
  v: { fontSize: "13.5px", color: colors.ink, fontVariantNumeric: "tabular-nums" },
  grow: { flex: 1, minWidth: 0 },
  cname: { fontWeight: 500, color: colors.ink },
  cmeta: { fontSize: "12.5px", color: colors.ink3, marginTop: "2px" },
  notes: { padding: "18px 20px", fontSize: "13.5px", color: colors.ink2, lineHeight: 1.55, whiteSpace: "pre-wrap" },
  pad: { padding: "18px 20px" },
  empty: { padding: "18px 20px", fontSize: "13px", color: colors.ink3 },
  btn: { display: "inline-flex", alignItems: "center", gap: "6px", padding: "7px 13px", borderRadius: radius.sm, border: 0, backgroundColor: colors.accent, color: colors.accentInk, cursor: "pointer", fontSize: "12.5px", fontWeight: 600 },
  ghostBtn: { display: "inline-flex", alignItems: "center", gap: "5px", padding: "6px 11px", borderRadius: radius.sm, border: `1px solid ${colors.line}`, backgroundColor: colors.bgElev, color: colors.ink2, cursor: "pointer", fontSize: "12px", fontWeight: 500 },
  dangerBtn: { display: "inline-flex", alignItems: "center", gap: "5px", padding: "6px 11px", borderRadius: radius.sm, border: `1px solid ${colors.dangerSoft}`, backgroundColor: colors.dangerSoft, color: colors.danger, cursor: "pointer", fontSize: "12px", fontWeight: 600 },
  rowActions: { display: "flex", gap: "6px", alignItems: "center", flexWrap: "wrap" },
  overlay: { position: "fixed", inset: 0, backgroundColor: "rgba(0,0,0,0.45)", display: "grid", placeItems: "center", zIndex: 70, padding: "16px" },
  modal: { width: "440px", maxWidth: "100%", backgroundColor: colors.bgElev, borderRadius: radius.lg, border: `1px solid ${colors.line}`, padding: "24px", boxShadow: colors.shadowPop },
  modalTitle: { fontSize: "17px", fontWeight: 600, marginBottom: "16px", color: colors.ink },
  field: { display: "block", marginBottom: "13px" },
  two: { display: "grid", gridTemplateColumns: "1fr 1fr", gap: "12px" },
  label: { display: "block", fontSize: "12px", color: colors.ink3, marginBottom: "5px" },
  control: { width: "100%", padding: "8px 10px", borderRadius: radius.sm, border: `1px solid ${colors.line}`, backgroundColor: colors.bg, color: colors.ink, fontSize: "13px", boxSizing: "border-box" },
  checkRow: { display: "flex", alignItems: "center", gap: "8px", fontSize: "13px", color: colors.ink2, marginBottom: "12px", cursor: "pointer" },
  modalActions: { display: "flex", justifyContent: "flex-end", gap: "8px", marginTop: "18px" },
  wfHeader: { display: "flex", alignItems: "center", justifyContent: "space-between", gap: "12px", padding: "14px 20px", borderBottom: `1px solid ${colors.line}`, backgroundColor: colors.bgSunken, flexWrap: "wrap" },
  wfItemRow: { display: "flex", alignItems: "center", gap: "10px", padding: "11px 20px", borderBottom: `1px solid ${colors.line}` },
  wfDoneText: { textDecoration: "line-through", color: colors.ink3 },
  inlineLink: { color: colors.accent, fontSize: "12px", textDecoration: "none", fontWeight: 500, marginLeft: "8px" },
  addItemBar: { display: "flex", gap: "8px", padding: "12px 20px", alignItems: "center" },
  docUploadBar: { display: "flex", gap: "10px", alignItems: "center", flexWrap: "wrap", padding: "14px 20px", borderBottom: `1px solid ${colors.line}`, backgroundColor: colors.bgSunken },
  selectInline: { padding: "6px 10px", borderRadius: radius.sm, border: `1px solid ${colors.line}`, backgroundColor: colors.bgElev, color: colors.ink, fontSize: "12.5px" },
  hiddenInput: { position: "absolute", width: "1px", height: "1px", padding: 0, margin: "-1px", overflow: "hidden", clip: "rect(0 0 0 0)", whiteSpace: "nowrap", border: 0 },
  docLink: { color: colors.accent, textDecoration: "none", fontSize: "12.5px", fontWeight: 500 },
  errMsg: { fontSize: "12px", color: colors.danger, padding: "8px 20px" },
});

const dayTone = (d: number): PillTone => (d < 0 ? "danger" : d < 30 ? "warn" : "default");
const fmtDate = (iso: string | null) =>
  iso ? new Date(`${iso}T00:00:00`).toLocaleDateString("en-GB", { day: "numeric", month: "short", year: "numeric" }) : "—";

const leaveStatusTone = (status: string): PillTone => {
  if (status === "approved") return "positive";
  if (status === "pending") return "warn";
  if (status === "rejected") return "danger";
  return "default";
};

function Row({ k, children }: { k: string; children: ReactNode }) {
  return (
    <>
      <div {...stylex.props(styles.k)}>{k}</div>
      <div {...stylex.props(styles.v)}>{children}</div>
    </>
  );
}

/** F10 / Issues #20 & #35 — a person's HR record: particulars, profile photo upload/crop/remove,
 * leave requests & calendar propagation, offboarding checklist workflow, and `hr_private` HR documents. */
export function PersonDetail() {
  const { id = "" } = useParams();
  const navigate = useNavigate();
  const qc = useQueryClient();
  const { token, can, userId, role, refreshMe } = useAuth();

  const canWrite = can("person", "write");
  const canHrAdmin = role === "principal" || can("person", "admin") || can("*", "admin");

  const personQ = useQuery({ queryKey: ["person", id, token], queryFn: () => getPerson(id, token) });
  const propsQ = useQuery({ queryKey: ["properties", token], queryFn: () => listProperties(token) });
  const leaveQ = useQuery({
    queryKey: ["person-leave", id, token],
    queryFn: () => listPersonLeave(id, token),
    enabled: Boolean(id),
    retry: false,
  });
  const offboardingQ = useQuery({
    queryKey: ["person-offboarding", id, token],
    queryFn: () => listPersonOffboarding(id, token),
    enabled: Boolean(id) && canWrite,
    retry: false,
  });
  const hrDocsQ = useQuery({
    queryKey: ["person-documents", id, token],
    queryFn: () => listPersonDocuments(id, token),
    enabled: Boolean(id),
    retry: false,
  });

  // Leave request modal state
  const [showLeaveModal, setShowLeaveModal] = useState(false);
  const [leaveType, setLeaveType] = useState<SubmitLeaveReq["leaveType"]>("annual");
  const [leaveStart, setLeaveStart] = useState("");
  const [leaveEnd, setLeaveEnd] = useState("");
  const [leaveNotes, setLeaveNotes] = useState("");

  // Offboarding modal & custom item state
  const [showOffboardModal, setShowOffboardModal] = useState(false);
  const [effectiveDate, setEffectiveDate] = useState(() => new Date().toISOString().slice(0, 10));
  const [deactivateAccount, setDeactivateAccount] = useState(true);
  const [offboardNotes, setOffboardNotes] = useState("");
  const [customItemTitle, setCustomItemTitle] = useState("");

  // HR document upload state
  const hrDocInputRef = useRef<HTMLInputElement>(null);
  const [docVisibility, setDocVisibility] = useState<"household" | "hr_private">(
    canHrAdmin ? "hr_private" : "household",
  );
  const [docCategory, setDocCategory] = useState("contract");

  const submitLeaveM = useMutation({
    mutationFn: () =>
      submitPersonLeave(
        id,
        {
          leaveType,
          startDate: leaveStart,
          endDate: leaveEnd,
          notes: leaveNotes.trim() || null,
        },
        token,
      ),
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ["person-leave", id] });
      setShowLeaveModal(false);
      setLeaveStart("");
      setLeaveEnd("");
      setLeaveNotes("");
    },
  });

  const reviewLeaveM = useMutation({
    mutationFn: ({ leaveId, action }: { leaveId: string; action: "approve" | "reject" | "cancel" }) =>
      reviewPersonLeave(id, leaveId, { action }, token),
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ["person-leave", id] });
      qc.invalidateQueries({ queryKey: ["calendar"] });
    },
  });

  const initiateOffboardM = useMutation({
    mutationFn: () =>
      initiatePersonOffboarding(
        id,
        {
          effectiveDate,
          deactivateAccount,
          notes: offboardNotes.trim() || null,
        },
        token,
      ),
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ["person-offboarding", id] });
      qc.invalidateQueries({ queryKey: ["person", id] });
      qc.invalidateQueries({ queryKey: ["people"] });
      setShowOffboardModal(false);
      setOffboardNotes("");
    },
  });

  const toggleItemM = useMutation({
    mutationFn: ({ wfId, itemId, completed }: { wfId: string; itemId: string; completed: boolean }) =>
      togglePersonOffboardingItem(id, wfId, itemId, completed, token),
    onSuccess: () => qc.invalidateQueries({ queryKey: ["person-offboarding", id] }),
  });

  const addItemM = useMutation({
    mutationFn: ({ wfId, title }: { wfId: string; title: string }) =>
      addPersonOffboardingItem(id, wfId, { kind: "custom", title }, token),
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ["person-offboarding", id] });
      setCustomItemTitle("");
    },
  });

  const completeOffboardM = useMutation({
    mutationFn: (wfId: string) => completePersonOffboarding(id, wfId, token),
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ["person-offboarding", id] });
      qc.invalidateQueries({ queryKey: ["person", id] });
      qc.invalidateQueries({ queryKey: ["people"] });
    },
  });

  const uploadHrDocM = useMutation({
    mutationFn: (file: File) =>
      uploadPersonDocument(
        id,
        file,
        {
          category: docCategory,
          visibility: canHrAdmin ? docVisibility : "household",
          propertyId: personQ.data?.propertyId ?? null,
          role: docCategory,
        },
        token,
      ),
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ["person-documents", id] });
      qc.invalidateQueries({ queryKey: ["docs-for", "person", id] });
    },
  });

  const back = (
    <button type="button" onClick={() => navigate("/people")} {...stylex.props(styles.back)}>
      ← People
    </button>
  );
  if (personQ.isPending)
    return (
      <div {...stylex.props(styles.page)}>
        {back}
        <Loading label="Loading the record…" />
      </div>
    );
  if (personQ.isError)
    return (
      <div {...stylex.props(styles.page)}>
        {back}
        <ErrorState error={personQ.error} />
      </div>
    );

  const p = personQ.data;
  const isSelf = Boolean(p.userId && userId && p.userId === userId);
  const canRequestLeave = canWrite || isSelf;
  const propName = propsQ.data?.find((x) => x.id === p.propertyId)?.name ?? null;
  const pe = daysUntil(p.permitExpiry);
  const rd = daysUntil(p.reviewDue);

  const leaveRows = leaveQ.data ?? [];
  const workflows = offboardingQ.data ?? [];
  const activeWf = workflows.find((w) => w.status === "in_progress") ?? workflows[0] ?? null;
  const hrDocs = hrDocsQ.data ?? [];

  return (
    <div {...stylex.props(styles.page)}>
      {back}
      <div {...stylex.props(styles.head)}>
        <AvatarSlot
          name={p.name}
          photoUrl={p.photoUrl}
          colour={p.colour}
          size={56}
          label={`Update photo for ${p.name}`}
          testId="person-avatar-slot"
          onUploaded={
            canWrite || isSelf
              ? async (docId) => {
                  await setPersonPhoto(id, token, docId);
                  qc.invalidateQueries({ queryKey: ["person", id] });
                  qc.invalidateQueries({ queryKey: ["people"] });
                  if (isSelf) await refreshMe();
                }
              : undefined
          }
          onRemoved={
            canWrite || isSelf
              ? async () => {
                  await removePersonPhoto(id, token);
                  qc.invalidateQueries({ queryKey: ["person", id] });
                  qc.invalidateQueries({ queryKey: ["people"] });
                  if (isSelf) await refreshMe();
                }
              : undefined
          }
        />
        <div>
          <h1 {...stylex.props(styles.name)} data-testid="person-name">
            {p.name}
          </h1>
          <div {...stylex.props(styles.sub)}>
            {[p.role, p.jurisdiction?.toUpperCase(), propName].filter(Boolean).join(" · ") || "—"}
          </div>
        </div>
        <div {...stylex.props(styles.headActions)}>
          {canRequestLeave && p.status !== "former" && (
            <button
              type="button"
              {...stylex.props(styles.ghostBtn)}
              data-testid="request-leave-btn"
              onClick={() => setShowLeaveModal(true)}
            >
              <Calendar size={13} /> Request leave
            </button>
          )}
          {canWrite && p.status !== "former" && !workflows.some((w) => w.status === "in_progress") && (
            <button
              type="button"
              {...stylex.props(styles.dangerBtn)}
              data-testid="initiate-offboarding-btn"
              onClick={() => setShowOffboardModal(true)}
            >
              Start offboarding
            </button>
          )}
        </div>
      </div>

      <div {...stylex.props(styles.pills)}>
        {p.status === "former" ? (
          <Pill tone="default">Former staff</Pill>
        ) : p.status === "offboarding" ? (
          <Pill tone="warn">Offboarding in progress</Pill>
        ) : (
          <Pill tone="positive">Active</Pill>
        )}
        {p.userId ? <Pill tone="accent">App access</Pill> : <Pill>No login</Pill>}
        {p.permitExpiry && pe != null && (
          <Pill tone={dayTone(pe)}>
            <Alert size={11} /> Permit · {pe < 0 ? "expired" : `${pe}d`}
          </Pill>
        )}
        {p.reviewDue && rd != null && <Pill tone={dayTone(rd)}>Review · {rd < 0 ? "overdue" : `${rd}d`}</Pill>}
        {!p.permitExpiry && !p.reviewDue && (
          <Pill>
            <Check size={11} /> compliant
          </Pill>
        )}
      </div>

      <div {...stylex.props(styles.section)}>
        <Card>
          <CardHeader>
            <CardTitle>Particulars &amp; contract</CardTitle>
          </CardHeader>
          <div {...stylex.props(styles.kv)}>
            <Row k="Role">{p.role ?? "—"}</Row>
            <Row k="Jurisdiction">{p.jurisdiction?.toUpperCase() ?? "—"}</Row>
            <Row k="Based at">{propName ?? "—"}</Row>
            <Row k="Contract">{p.contractType ?? "—"}</Row>
            <Row k="Start date">{fmtDate(p.startDate)}</Row>
            <Row k="End date">{fmtDate(p.endDate)}</Row>
            <Row k="Work permit no.">{p.workPermitNo ?? "—"}</Row>
            <Row k="Permit expiry">{fmtDate(p.permitExpiry)}</Row>
            <Row k="Next review">{fmtDate(p.reviewDue)}</Row>
            <Row k="Payroll ref.">{p.payrollRef ?? "—"}</Row>
          </div>
        </Card>
      </div>

      {/* Issue #20 — Leave workflow & calendar propagation */}
      <div {...stylex.props(styles.section)} data-testid="leave-section">
        <Card>
          <CardHeader>
            <CardTitle>Leave &amp; absence · {leaveRows.length}</CardTitle>
            {canRequestLeave && p.status !== "former" && (
              <button
                type="button"
                {...stylex.props(styles.ghostBtn)}
                onClick={() => setShowLeaveModal(true)}
              >
                <Plus size={12} /> New request
              </button>
            )}
          </CardHeader>
          {leaveRows.length === 0 ? (
            <div {...stylex.props(styles.empty)}>No leave requests recorded yet.</div>
          ) : (
            leaveRows.map((lr) => (
              <CardRow key={lr.id} testId="leave-row">
                <div {...stylex.props(styles.grow)}>
                  <div {...stylex.props(styles.cname)}>
                    {lr.leaveType.charAt(0).toUpperCase() + lr.leaveType.slice(1)} leave · {fmtDate(lr.startDate)} →{" "}
                    {fmtDate(lr.endDate)} ({lr.daysCount}d)
                  </div>
                  <div {...stylex.props(styles.cmeta)}>
                    {[
                      lr.notes,
                      lr.reviewedByName ? `Reviewed by ${lr.reviewedByName}` : null,
                    ]
                      .filter(Boolean)
                      .join(" · ") || "Household schedule"}
                  </div>
                </div>
                <div {...stylex.props(styles.rowActions)}>
                  <Pill tone={leaveStatusTone(lr.status)}>{lr.status}</Pill>
                  {lr.calendarEventId && (
                    <Pill tone="accent">
                      <Calendar size={11} /> On calendar
                    </Pill>
                  )}
                  {canWrite && lr.status === "pending" && (
                    <>
                      <button
                        type="button"
                        {...stylex.props(styles.btn)}
                        data-testid={`approve-leave-${lr.id}`}
                        disabled={reviewLeaveM.isPending}
                        onClick={() => reviewLeaveM.mutate({ leaveId: lr.id, action: "approve" })}
                      >
                        Approve
                      </button>
                      <button
                        type="button"
                        {...stylex.props(styles.ghostBtn)}
                        data-testid={`reject-leave-${lr.id}`}
                        disabled={reviewLeaveM.isPending}
                        onClick={() => reviewLeaveM.mutate({ leaveId: lr.id, action: "reject" })}
                      >
                        Reject
                      </button>
                    </>
                  )}
                  {(canWrite || isSelf) && (lr.status === "pending" || lr.status === "approved") && (
                    <button
                      type="button"
                      {...stylex.props(styles.ghostBtn)}
                      data-testid={`cancel-leave-${lr.id}`}
                      disabled={reviewLeaveM.isPending}
                      onClick={() => reviewLeaveM.mutate({ leaveId: lr.id, action: "cancel" })}
                    >
                      <X size={11} /> Cancel
                    </button>
                  )}
                </div>
              </CardRow>
            ))
          )}
        </Card>
      </div>

      {/* Issue #20 — Offboarding checklist, asset return & access revocation (Manager+) */}
      {canWrite && (
        <div {...stylex.props(styles.section)} data-testid="offboarding-section">
          <Card>
            <CardHeader>
              <CardTitle>Offboarding &amp; handover</CardTitle>
              {!activeWf && p.status !== "former" && (
                <button
                  type="button"
                  {...stylex.props(styles.ghostBtn)}
                  onClick={() => setShowOffboardModal(true)}
                >
                  Initiate offboarding
                </button>
              )}
            </CardHeader>
            {!activeWf ? (
              <div {...stylex.props(styles.empty)}>
                No offboarding workflow active. Initiating offboarding automatically gathers assets in custody, open tasks, and access revocation steps.
              </div>
            ) : (
              <div>
                <div {...stylex.props(styles.wfHeader)}>
                  <div>
                    <div {...stylex.props(styles.cname)}>
                      Effective {fmtDate(activeWf.effectiveDate)} ·{" "}
                      {activeWf.items.filter((i) => i.completed).length}/{activeWf.items.length} completed
                    </div>
                    <div {...stylex.props(styles.cmeta)}>
                      {activeWf.deactivateAccount
                        ? "Deactivates user login & revokes mobile push devices upon completion"
                        : "Preserves user login"}
                      {activeWf.notes ? ` · ${activeWf.notes}` : ""}
                    </div>
                  </div>
                  <div {...stylex.props(styles.rowActions)}>
                    <Pill tone={activeWf.status === "completed" ? "positive" : "warn"}>{activeWf.status}</Pill>
                    {activeWf.status === "in_progress" && (
                      <button
                        type="button"
                        {...stylex.props(styles.btn)}
                        data-testid="complete-offboarding-btn"
                        disabled={
                          completeOffboardM.isPending ||
                          activeWf.items.some((i) => !i.completed)
                        }
                        title={
                          activeWf.items.some((i) => !i.completed)
                            ? "Complete every checklist item before finalizing offboarding"
                            : "Finalize offboarding"
                        }
                        onClick={() => completeOffboardM.mutate(activeWf.id)}
                      >
                        <Check size={12} /> Complete offboarding
                      </button>
                    )}
                  </div>
                </div>

                {activeWf.items.map((item) => (
                  <div key={item.id} {...stylex.props(styles.wfItemRow)} data-testid="offboarding-item">
                    <input
                      type="checkbox"
                      aria-label={item.title}
                      checked={item.completed}
                      disabled={activeWf.status !== "in_progress" || toggleItemM.isPending}
                      onChange={(e) =>
                        toggleItemM.mutate({
                          wfId: activeWf.id,
                          itemId: item.id,
                          completed: e.target.checked,
                        })
                      }
                    />
                    <div {...stylex.props(styles.grow)}>
                      <span {...stylex.props(styles.cname, item.completed && styles.wfDoneText)}>
                        {item.title}
                      </span>
                      {item.targetAssetId && (
                        <Link to={`/inventory/${item.targetAssetId}`} {...stylex.props(styles.inlineLink)}>
                          View asset →
                        </Link>
                      )}
                      {item.targetTaskId && (
                        <Link to="/tasks" {...stylex.props(styles.inlineLink)}>
                          View task →
                        </Link>
                      )}
                    </div>
                    <Pill>{item.kind.replace("_", " ")}</Pill>
                  </div>
                ))}

                {activeWf.status === "in_progress" && (
                  <form
                    {...stylex.props(styles.addItemBar)}
                    onSubmit={(e) => {
                      e.preventDefault();
                      if (customItemTitle.trim()) {
                        addItemM.mutate({ wfId: activeWf.id, title: customItemTitle.trim() });
                      }
                    }}
                  >
                    <input
                      {...stylex.props(styles.control)}
                      aria-label="Add offboarding checklist item"
                      placeholder="Add custom handover step…"
                      value={customItemTitle}
                      onChange={(e) => setCustomItemTitle(e.target.value)}
                    />
                    <button
                      type="submit"
                      {...stylex.props(styles.ghostBtn)}
                      disabled={!customItemTitle.trim() || addItemM.isPending}
                    >
                      <Plus size={12} /> Add
                    </button>
                  </form>
                )}

                {completeOffboardM.isError && (
                  <div {...stylex.props(styles.errMsg)}>
                    Could not complete offboarding — ensure all checklist items are checked.
                  </div>
                )}
              </div>
            )}
          </Card>
        </div>
      )}

      <div {...stylex.props(styles.section)}>
        <Card>
          <CardHeader>
            <CardTitle>Emergency contacts · {p.emergencyContacts.length}</CardTitle>
          </CardHeader>
          {p.emergencyContacts.length === 0 ? (
            <div {...stylex.props(styles.empty)}>No emergency contacts on file.</div>
          ) : (
            p.emergencyContacts.map((c, i) => (
              <CardRow key={`${c.name}-${i}`}>
                <div {...stylex.props(styles.grow)}>
                  <div {...stylex.props(styles.cname)} data-testid="emergency-contact">
                    {c.name}
                  </div>
                  <div {...stylex.props(styles.cmeta)}>
                    {[c.relation, c.phone].filter(Boolean).join(" · ") || "—"}
                  </div>
                </div>
              </CardRow>
            ))
          )}
        </Card>
      </div>

      {p.notes && (
        <div {...stylex.props(styles.section)}>
          <Card>
            <CardHeader>
              <CardTitle>Notes</CardTitle>
            </CardHeader>
            <div {...stylex.props(styles.notes)}>{p.notes}</div>
          </Card>
        </div>
      )}

      {/* Issue #20 — HR documents with explicit `hr_private` isolation badge & upload */}
      <div {...stylex.props(styles.section)} data-testid="hr-documents-section">
        <Card>
          <CardHeader>
            <CardTitle>HR documents</CardTitle>
            {canHrAdmin && (
              <Pill tone="accent">
                <Lock size={11} /> HR Private enabled
              </Pill>
            )}
          </CardHeader>

          {canWrite && (
            <div {...stylex.props(styles.docUploadBar)}>
              <select
                {...stylex.props(styles.selectInline)}
                aria-label="HR document category"
                value={docCategory}
                onChange={(e) => setDocCategory(e.target.value)}
              >
                <option value="contract">Employment contract</option>
                <option value="permit">Passport / work permit</option>
                <option value="compensation">Compensation / letter</option>
                <option value="hr">General HR record</option>
              </select>

              {canHrAdmin && (
                <select
                  {...stylex.props(styles.selectInline)}
                  aria-label="HR document visibility"
                  value={docVisibility}
                  onChange={(e) => setDocVisibility(e.target.value as "household" | "hr_private")}
                >
                  <option value="hr_private">HR Private (Principal / person:admin only)</option>
                  <option value="household">Household (Operational managers)</option>
                </select>
              )}

              <button
                type="button"
                {...stylex.props(styles.ghostBtn)}
                data-testid="upload-hr-doc-btn"
                disabled={uploadHrDocM.isPending}
                onClick={() => hrDocInputRef.current?.click()}
              >
                <Plus size={12} /> {uploadHrDocM.isPending ? "Uploading…" : "Upload HR file"}
              </button>
              <input
                ref={hrDocInputRef}
                {...stylex.props(styles.hiddenInput)}
                type="file"
                accept="application/pdf,image/*,.doc,.docx"
                aria-label="Choose HR document"
                onChange={(e) => {
                  const file = e.target.files?.[0];
                  if (file) uploadHrDocM.mutate(file);
                  e.target.value = "";
                }}
              />
            </div>
          )}

          {hrDocs.map((doc) => (
            <CardRow key={doc.id} testId="hr-doc-row">
              <DocIcon size={16} />
              <div {...stylex.props(styles.grow)}>
                <div {...stylex.props(styles.cname)}>{doc.name}</div>
                <div {...stylex.props(styles.cmeta)}>
                  {[doc.category, doc.role].filter(Boolean).join(" · ")}
                </div>
              </div>
              <div {...stylex.props(styles.rowActions)}>
                {doc.visibility === "hr_private" ? (
                  <Pill tone="warn">
                    <Lock size={11} /> hr_private
                  </Pill>
                ) : (
                  <Pill>{doc.visibility}</Pill>
                )}
                {doc.url && (
                  <a
                    {...stylex.props(styles.docLink)}
                    href={doc.url}
                    target="_blank"
                    rel="noreferrer"
                  >
                    Open →
                  </a>
                )}
              </div>
            </CardRow>
          ))}

          <div {...stylex.props(styles.pad)}>
            <MediaGallery
              targetType="person"
              targetId={id}
              propertyId={p.propertyId}
              label="documents"
              readOnly={!canWrite}
            />
          </div>
        </Card>
      </div>

      {/* F47 — identity colour picker, shown only when viewing your own record */}
      {isSelf && (
        <div {...stylex.props(styles.section)}>
          <Card>
            <CardHeader>
              <CardTitle>Your colour</CardTitle>
            </CardHeader>
            <div {...stylex.props(styles.pad)}>
              <ColourPicker name={p.name} current={p.colour} />
            </div>
          </Card>
        </div>
      )}

      {/* Leave Request Modal */}
      {showLeaveModal && (
        <div
          {...stylex.props(styles.overlay)}
          role="dialog"
          aria-modal="true"
          aria-label={`Request leave for ${p.name}`}
          onClick={() => setShowLeaveModal(false)}
        >
          <form
            {...stylex.props(styles.modal)}
            data-testid="leave-request-modal"
            onClick={(e) => e.stopPropagation()}
            onSubmit={(e) => {
              e.preventDefault();
              if (leaveStart && leaveEnd) submitLeaveM.mutate();
            }}
          >
            <div {...stylex.props(styles.modalTitle)}>Request leave · {p.name}</div>
            <label {...stylex.props(styles.field)}>
              <span {...stylex.props(styles.label)}>Leave type</span>
              <select
                {...stylex.props(styles.control)}
                aria-label="Leave type"
                value={leaveType}
                onChange={(e) => setLeaveType(e.target.value as SubmitLeaveReq["leaveType"])}
              >
                <option value="annual">Annual leave</option>
                <option value="sick">Sick leave</option>
                <option value="compassionate">Compassionate leave</option>
                <option value="unpaid">Unpaid leave</option>
                <option value="other">Other</option>
              </select>
            </label>
            <div {...stylex.props(styles.two)}>
              <label {...stylex.props(styles.field)}>
                <span {...stylex.props(styles.label)}>Start date</span>
                <input
                  {...stylex.props(styles.control)}
                  type="date"
                  aria-label="Leave start date"
                  value={leaveStart}
                  onChange={(e) => setLeaveStart(e.target.value)}
                  required
                />
              </label>
              <label {...stylex.props(styles.field)}>
                <span {...stylex.props(styles.label)}>End date</span>
                <input
                  {...stylex.props(styles.control)}
                  type="date"
                  aria-label="Leave end date"
                  value={leaveEnd}
                  onChange={(e) => setLeaveEnd(e.target.value)}
                  required
                />
              </label>
            </div>
            <label {...stylex.props(styles.field)}>
              <span {...stylex.props(styles.label)}>Notes (optional)</span>
              <input
                {...stylex.props(styles.control)}
                aria-label="Leave notes"
                value={leaveNotes}
                onChange={(e) => setLeaveNotes(e.target.value)}
                placeholder="Handover cover or travel details"
              />
            </label>
            <div {...stylex.props(styles.modalActions)}>
              <button
                type="button"
                {...stylex.props(styles.ghostBtn)}
                onClick={() => setShowLeaveModal(false)}
              >
                Cancel
              </button>
              <button
                type="submit"
                {...stylex.props(styles.btn)}
                disabled={!leaveStart || !leaveEnd || submitLeaveM.isPending}
              >
                {submitLeaveM.isPending ? "Submitting…" : "Submit request"}
              </button>
            </div>
          </form>
        </div>
      )}

      {/* Offboarding Initiation Modal */}
      {showOffboardModal && (
        <div
          {...stylex.props(styles.overlay)}
          role="dialog"
          aria-modal="true"
          aria-label={`Initiate offboarding for ${p.name}`}
          onClick={() => setShowOffboardModal(false)}
        >
          <form
            {...stylex.props(styles.modal)}
            data-testid="offboarding-modal"
            onClick={(e) => e.stopPropagation()}
            onSubmit={(e) => {
              e.preventDefault();
              if (effectiveDate) initiateOffboardM.mutate();
            }}
          >
            <div {...stylex.props(styles.modalTitle)}>Start offboarding · {p.name}</div>
            <label {...stylex.props(styles.field)}>
              <span {...stylex.props(styles.label)}>Effective departure date</span>
              <input
                {...stylex.props(styles.control)}
                type="date"
                aria-label="Effective date"
                value={effectiveDate}
                onChange={(e) => setEffectiveDate(e.target.value)}
                required
              />
            </label>
            <label {...stylex.props(styles.checkRow)}>
              <input
                type="checkbox"
                checked={deactivateAccount}
                onChange={(e) => setDeactivateAccount(e.target.checked)}
              />
              <span>Deactivate Kanzen login &amp; revoke push devices on completion</span>
            </label>
            <label {...stylex.props(styles.field)}>
              <span {...stylex.props(styles.label)}>Handover notes (optional)</span>
              <input
                {...stylex.props(styles.control)}
                aria-label="Offboarding notes"
                value={offboardNotes}
                onChange={(e) => setOffboardNotes(e.target.value)}
                placeholder="Notice period & key collection notes"
              />
            </label>
            <div {...stylex.props(styles.modalActions)}>
              <button
                type="button"
                {...stylex.props(styles.ghostBtn)}
                onClick={() => setShowOffboardModal(false)}
              >
                Cancel
              </button>
              <button
                type="submit"
                {...stylex.props(styles.dangerBtn)}
                disabled={!effectiveDate || initiateOffboardM.isPending}
              >
                {initiateOffboardM.isPending ? "Starting…" : "Create checklist"}
              </button>
            </div>
          </form>
        </div>
      )}
    </div>
  );
}
