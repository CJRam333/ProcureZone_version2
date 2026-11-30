import React, { useState, useEffect } from 'react';
import { useNavigate, useParams } from 'react-router-dom';
import {
  Card,
  Row,
  Col,
  Table,
  Button,
  Badge,
  Form,
  Modal,
  Alert,
  Tab,
  Tabs,
  Spinner,
  OverlayTrigger,
  Tooltip,
} from 'react-bootstrap';
import { useQuery, useMutation, useQueryClient } from '@tanstack/react-query';
import { format, isValid, parseISO } from 'date-fns';
import {
  FaArrowLeft,
  FaEdit,
  FaPaperPlane,
  FaCheck,
  FaTimes,
  FaPrint,
  FaFileAlt,
  FaHistory,
} from 'react-icons/fa';
import { QUANTITY_INPUT_PROPS, firstQuantityError, quantityError } from '../../utils/quantity';
import { PageHeader, LoadingSpinner } from '../../components/common';
import { indentsApi, getErrorMessage } from '../../api';
import { useAuth } from '../../contexts/AuthContext';
import { INDENT_STATUS_COLORS } from '../../constants/indentStatus';

// Safe date formatter that handles null/undefined/invalid dates
const formatDate = (dateValue: string | Date | null | undefined, formatStr: string = 'dd MMM yyyy'): string => {
  if (!dateValue) return 'N/A';
  try {
    const date = typeof dateValue === 'string' ? parseISO(dateValue) : dateValue;
    return isValid(date) ? format(date, formatStr) : 'N/A';
  } catch {
    return 'N/A';
  }
};

// Friendly labels for quantity-history stage codes ('RM' | 'DEPTHEAD')
const stageLabel = (stage: string | undefined): string => {
  const s = (stage ?? '').toUpperCase();
  if (s === 'RM') return 'RM';
  if (s === 'DEPTHEAD' || s === 'DEPT_HEAD') return 'Dept. Head';
  return stage ?? '';
};

// Status helpers based on backend IndentStatus IDs (1-based)
const STATUS_DRAFT = 1;
const STATUS_SUBMITTED = 2;
const STATUS_DEPT_HEAD_APPROVED = 3;
const STATUS_REJECTED = 4;           // ID 4 = Rejected (legacy DB compatible)

// Procurement sub-status labels (indent_procurement_status FK)
const PROC_SUB_LABELS: Record<number, string> = {
  4: 'Awaiting Procurement',
  5: 'Quotations Collected',
  6: 'Negotiation Done',
  7: 'PO Released',
  8: 'Hold',
  9: 'Cash Buy',
  10: 'Goods Receipt',
  11: 'Goods Issued',
};

const getStatusLabel = (_statusId: number | null | undefined, displayStatus: string | null | undefined): string => {
  return displayStatus || 'Unknown';
};

const getStatusVariant = (_statusId: number | null | undefined, displayStatus?: string | null): string => {
  return (displayStatus ? INDENT_STATUS_COLORS[displayStatus] : undefined) ?? 'secondary';
};

const IndentDetailPage: React.FC = () => {
  const { id } = useParams<{ id: string }>();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const { hasAnyRole, user } = useAuth();

  const [showApproveModal, setShowApproveModal] = useState(false);
  const [showRejectModal, setShowRejectModal] = useState(false);
  const [approvalComments, setApprovalComments] = useState('');
  const [rejectionReason, setRejectionReason] = useState('');
  const [error, setError] = useState<string | null>(null);
  const [procSubStatus, setProcSubStatus] = useState<number>(5);
  const [procPoNumber, setProcPoNumber] = useState('');
  const [procDeliveryDate, setProcDeliveryDate] = useState('');
  const [procRemarks, setProcRemarks] = useState('');
  // Per-line editable quantity during the user's OWN approval turn, keyed by detail id.
  const [qtyEdits, setQtyEdits] = useState<Record<number, number>>({});

  // Validate id parameter
  const numericId = id ? Number(id) : Number.NaN;
  const isValidId = !Number.isNaN(numericId) && numericId > 0;

  // Fetch indent details
  // eslint-disable-next-line @typescript-eslint/no-explicit-any
  const { data: indent, isLoading, error: fetchError } = useQuery<any>({
    queryKey: ['indent', id],
    queryFn: () => indentsApi.getById(numericId),
    enabled: isValidId,
  });

  // Dropdown must reflect the saved procurement sub-status on load.
  // 4 means "arrived at procurement, no sub-status yet" — keep the default (5).
  useEffect(() => {
    const saved = indent?.procurementStatusId;
    if (saved && saved >= 5 && saved <= 9) {
      setProcSubStatus(saved);
    }
  }, [indent]);

  // Seed the editable-quantity map from each line's current effective quantity
  // (so an already-approved reduction is the starting point, not the raw original).
  useEffect(() => {
    // eslint-disable-next-line @typescript-eslint/no-explicit-any
    const list: any[] = indent?.details ?? [];
    if (list.length > 0) {
      const init: Record<number, number> = {};
      list.forEach((item) => {
        init[item.id] = Number(item.currentEffectiveQuantity ?? item.quantity ?? 0);
      });
      setQtyEdits(init);
    }
  }, [indent]);

  // Mutations
  const submitMutation = useMutation({
    mutationFn: () => indentsApi.submit(numericId),
    onSuccess: () => {
      queryClient.invalidateQueries({ queryKey: ['indent', id] });
      queryClient.invalidateQueries({ queryKey: ['indents'] });
    },
    onError: (err) => setError(getErrorMessage(err)),
  });

  const approveMutation = useMutation({
    mutationFn: () => {
      // Stage is derived here (not from later-declared consts) so this closure has no TDZ deps.
      // eslint-disable-next-line @typescript-eslint/no-explicit-any
      const list: any[] = indent?.details ?? [];
      // The stage is the SERVER's derivation (same guard that will check this call).
      const l1 = indent?.workflowStage === 'RM';
      const l2 = indent?.workflowStage === 'HOD';
      // Send every editable line; the backend audits only the values that actually changed.
      if (l1) {
        const adjustments = list.map((item) => ({
          detailId: item.id,
          rmQuantity: qtyEdits[item.id] ?? Number(item.currentEffectiveQuantity ?? item.quantity ?? 0),
        }));
        return indentsApi.l1Approve(numericId, { remarks: approvalComments, adjustments });
      }
      if (l2) {
        const adjustments = list.map((item) => ({
          detailId: item.id,
          deptQuantity: qtyEdits[item.id] ?? Number(item.currentEffectiveQuantity ?? item.quantity ?? 0),
        }));
        return indentsApi.l2Approve(numericId, { remarks: approvalComments, adjustments });
      }
      // Fallback: no recognised approval stage — behave like the original remarks-only approve.
      return indentsApi.approve(numericId, { remarks: approvalComments });
    },
    onSuccess: () => {
      queryClient.invalidateQueries({ queryKey: ['indent', id] });
      queryClient.invalidateQueries({ queryKey: ['indents'] });
      setShowApproveModal(false);
      setApprovalComments('');
    },
    onError: (err) => setError(getErrorMessage(err)),
  });

  const rejectMutation = useMutation({
    mutationFn: () => indentsApi.reject(numericId, { reason: rejectionReason }),
    onSuccess: () => {
      queryClient.invalidateQueries({ queryKey: ['indent', id] });
      queryClient.invalidateQueries({ queryKey: ['indents'] });
      setShowRejectModal(false);
      setRejectionReason('');
    },
    onError: (err) => setError(getErrorMessage(err)),
  });

  const procurementUpdateMutation = useMutation({
    mutationFn: () => indentsApi.procurementUpdate(numericId, {
      procurementSubStatus: procSubStatus,
      ...(procSubStatus === 7 && { poNumber: procPoNumber, deliveryDate: procDeliveryDate }),
      ...(procSubStatus === 8 && { remarks: procRemarks }),
      ...(procSubStatus === 9 && { deliveryDate: procDeliveryDate }),
    }),
    onSuccess: () => {
      queryClient.invalidateQueries({ queryKey: ['indent', id] });
      queryClient.invalidateQueries({ queryKey: ['indents'] });
    },
    onError: (err) => setError(getErrorMessage(err)),
  });

  if (isLoading) {
    return <LoadingSpinner fullPage text="Loading indent details..." />;
  }

  if (!isValidId || fetchError || !indent) {
    let errorMessage = 'Indent not found';
    if (!isValidId) errorMessage = 'Invalid indent ID';
    else if (fetchError) errorMessage = getErrorMessage(fetchError);

    return (
      <div className="text-center py-5">
        <Alert variant="danger">{errorMessage}</Alert>
        <Button variant="primary" onClick={() => navigate('/indents')}>
          Back to Indents
        </Button>
      </div>
    );
  }

  // Map backend fields to usable variables (handle both naming conventions)
  const statusId = indent.statusId ?? indent.status;
  const displayStatus = indent.displayStatus ?? indent.statusName ?? '';
  const employeeName = indent.employeeName ?? indent.requestedByName ?? 'Unknown';
  const createdDate = indent.indentDate ?? indent.createdAt;
  const deliveryDate = indent.deliveryDate ?? indent.requiredDate;
  const comments = indent.comments ?? indent.purpose ?? '';
  const remarks = indent.remarks ?? '';
  const approvedByName = indent.approvedByName ?? '';
  const approvedByDate = indent.approvedByDate ?? indent.approvedAt;
  const finalApprovedByName = indent.finalApprovedByName ?? '';
  const finalApprovedDate = indent.finalApprovedDate ?? '';

  // Get details array — backend IndentResponse uses 'details' (canonical)
  const details = indent.details ?? [];

  // Owner rule 2026-11-29: the RM / HOD adjust boxes take whole numbers of at least 1. The edited values are only
  // sent on the RM and HOD turns (see approveMutation), so only then can they block the Approve button.
  const adjustingQuantities = indent.workflowStage === 'RM' || indent.workflowStage === 'HOD';
  const approveQtyError = adjustingQuantities ? firstQuantityError(Object.values(qtyEdits)) : null;

  // Calculate total value from details
  const totalValue = details.reduce(
    // eslint-disable-next-line @typescript-eslint/no-explicit-any
    (sum: number, item: any) => {
      const qty = item.quantity ?? item.requestedQuantity ?? 0;
      const rate = item.pricing ?? item.estimatedRate ?? 0;
      return sum + (Number(qty) * Number(rate));
    },
    0
  );

  // Three-column workflow state from backend (IndentResponse exposes these directly)
  const approvedStatusId: number = (indent.approvedStatusId as number | null | undefined) ?? 1;
  const finalStatusId: number = (indent.finalStatusId as number | null | undefined) ?? 1;
  const procurementStatusIdVal: number = (indent.procurementStatusId as number | null | undefined) ?? 1;

  // L1: submitted, awaiting RM review (approvedStatus=1)
  const awaitingL1 = statusId >= STATUS_SUBMITTED && approvedStatusId === 1;
  // L2: RM approved, awaiting Dept Head (approvedStatus=3, finalStatus=1)
  const awaitingL2 = approvedStatusId === 3 && finalStatusId === 1;

  // True unsubmitted draft: Spring status=1 (Draft) AND no workflow progress in the
  // three-column model. Migrated legacy indents also carry status=1 (legacy used the
  // column as an active flag), so the three-column check is what hides Edit/Submit
  // on legacy rows that are already deep in the workflow (e.g. PO Released 3-4-7).
  const isTrueDraft = statusId === STATUS_DRAFT
    && approvedStatusId === 1 && finalStatusId === 1 && procurementStatusIdVal === 1;

  // Permissions — multi-stage approval
  const canEdit = isTrueDraft && hasAnyRole(['SUPERADMIN', 'ADMIN', 'USER', 'DEPTHEAD', 'SUPERVISOR']);
  // Submit is creator-only (server enforces it too): the Supervisor / Dept-Head routing bypasses
  // attach to whoever submits, so nobody may submit someone else's draft.
  const canSubmit = isTrueDraft && user?.employeeNumber != null && indent.createdById === user.employeeNumber;

  // Approve/Reject buttons exist ONLY for the two approval stages, and ONLY for the one person whose
  // turn it is: the raiser's own RM at the RM stage, the HOD above the RM at the HOD stage. The server
  // computes this with the same guard that enforces the action (never ADMIN-by-role, never the raiser,
  // never an RM/HOD outside the reporting chain). Once the indent reaches procurement there is no
  // approve/reject here - PROCUREMENT works exclusively through the status-update card below.
  const canApprove = indent.canApprove === true;

  // Dynamic approve button label — describes the workflow stage
  const approveLabel = awaitingL1 ? 'Approve (RM Review)'
    : awaitingL2 ? 'Approve (Dept Head)'
    : 'Approve';

  // Quantity is editable ONLY when the existing approval gating says it is this user's turn
  // AND the indent sits at that exact stage: L1 edits rmQuantity, L2 edits deptQuantity.
  const isL1Turn = canApprove && awaitingL1;
  const isL2Turn = canApprove && awaitingL2;

  const isProcurementStage = finalStatusId === 4 && procurementStatusIdVal >= 4 && procurementStatusIdVal <= 9;
  // PO Released (7) and Cash Buy (9) are terminal — the procurement workflow is complete.
  // Hold (8) is NOT terminal: procurement can move a held indent to PO Released / Cash Buy later.
  const isTerminalStatus = procurementStatusIdVal === 7 || procurementStatusIdVal === 9;
  // Only a real PROCUREMENT user (ADMIN confers nothing) and only at the server-derived Procurement stage
  // (so a rejected / cancelled indent never offers the update card).
  const canUpdateProcurement = isProcurementStage && !isTerminalStatus
    && indent.workflowStage === 'PROCUREMENT' && (user?.roles.includes('PROCUREMENT') ?? false);
  const showTerminalSummary = isProcurementStage && isTerminalStatus;

  return (
    <div>
      <PageHeader
        title={`Indent ${indent.indentNumber}`}
        subtitle={`Requested by ${employeeName} on ${formatDate(createdDate)}`}
        breadcrumbs={[
          { label: 'Dashboard', path: '/dashboard' },
          { label: 'Indents', path: '/indents' },
          { label: indent.indentNumber },
        ]}
        actions={
          <div className="d-flex flex-wrap gap-2">
            <Button variant="outline-secondary" onClick={() => navigate('/indents')}>
              <FaArrowLeft className="me-2" /> Back
            </Button>
            <Button variant="outline-secondary" onClick={() => window.print()}>
              <FaPrint className="me-2" /> Print
            </Button>
            {canEdit && (
              <Button variant="primary" onClick={() => navigate(`/indents/${id}/edit`)}>
                <FaEdit className="me-2" /> Edit
              </Button>
            )}
          </div>
        }
      />

      {error && (
        <Alert variant="danger" dismissible onClose={() => setError(null)}>
          {error}
        </Alert>
      )}

      {/* Status and Actions Bar */}
      <Card className="mb-4">
        <Card.Body className="d-flex flex-wrap justify-content-between align-items-center gap-3">
          <div className="d-flex flex-wrap gap-3 align-items-center">
            <div>
              <small className="text-muted d-block">Status</small>
              <Badge bg={getStatusVariant(statusId, displayStatus)} className="fs-6">
                {getStatusLabel(statusId, displayStatus)}
              </Badge>
            </div>
            <div className="vr d-none d-sm-block" />
            <div>
              <small className="text-muted d-block">Items</small>
              <strong>{details.length}</strong>
            </div>
            {/* Procurement status + delivery, consolidated here from the former terminal-summary
                card below (the status badge that card also showed was redundant with the Status
                field above, so it was dropped). */}
            {showTerminalSummary && (
              <>
                <div className="vr d-none d-sm-block" />
                <div>
                  <small className="text-muted d-block">Procurement</small>
                  <strong>
                    {procurementStatusIdVal === 7 ? 'PO Released' : 'Cash Buy'}
                    {procurementStatusIdVal === 7 && indent.poNumber && <> — PO# {indent.poNumber}</>}
                  </strong>
                </div>
                {deliveryDate && (
                  <>
                    <div className="vr d-none d-sm-block" />
                    <div>
                      <small className="text-muted d-block">Delivery</small>
                      <strong>{formatDate(deliveryDate)}</strong>
                    </div>
                  </>
                )}
              </>
            )}
          </div>

          <div className="d-flex flex-wrap gap-2">
            {canSubmit && (
              <Button
                variant="warning"
                onClick={() => submitMutation.mutate()}
                disabled={submitMutation.isPending}
              >
                {submitMutation.isPending ? (
                  <Spinner as="span" animation="border" size="sm" className="me-2" />
                ) : (
                  <FaPaperPlane className="me-2" />
                )}
                Submit for Approval
              </Button>
            )}
            {canApprove && (
              <>
                <Button variant="success" onClick={() => setShowApproveModal(true)}>
                  <FaCheck className="me-2" /> {approveLabel}
                </Button>
                <Button variant="danger" onClick={() => setShowRejectModal(true)}>
                  <FaTimes className="me-2" /> Reject
                </Button>
              </>
            )}
          </div>
        </Card.Body>
      </Card>

      {canUpdateProcurement && (
        <Card className="mb-4">
          <Card.Header>
            <h5 className="mb-0">Procurement Status Update</h5>
          </Card.Header>
          <Card.Body>
            <Row className="g-3 align-items-end">
              <Col md={3}>
                <Form.Group>
                  <Form.Label>Status</Form.Label>
                  <Form.Select value={procSubStatus} onChange={(e) => { setProcSubStatus(Number(e.target.value)); setProcPoNumber(''); setProcDeliveryDate(''); setProcRemarks(''); }}>
                    <option value={5}>Quotations Collected</option>
                    <option value={6}>Negotiation Done</option>
                    <option value={7}>PO Released</option>
                    <option value={8}>Hold</option>
                    <option value={9}>Cash Buy</option>
                  </Form.Select>
                </Form.Group>
              </Col>
              {procSubStatus === 7 && (
                <>
                  <Col md={3}>
                    <Form.Group>
                      <Form.Label>PO Number</Form.Label>
                      <Form.Control value={procPoNumber} onChange={(e) => setProcPoNumber(e.target.value)} placeholder="PO Number" />
                    </Form.Group>
                  </Col>
                  <Col md={3}>
                    <Form.Group>
                      <Form.Label>Delivery Date</Form.Label>
                      <Form.Control type="date" value={procDeliveryDate} onChange={(e) => setProcDeliveryDate(e.target.value)} />
                    </Form.Group>
                  </Col>
                </>
              )}
              {procSubStatus === 8 && (
                <Col md={5}>
                  <Form.Group>
                    <Form.Label>Remarks</Form.Label>
                    <Form.Control value={procRemarks} onChange={(e) => setProcRemarks(e.target.value)} placeholder="Reason for hold..." />
                  </Form.Group>
                </Col>
              )}
              {procSubStatus === 9 && (
                <Col md={3}>
                  <Form.Group>
                    <Form.Label>Delivery Date</Form.Label>
                    <Form.Control type="date" value={procDeliveryDate} onChange={(e) => setProcDeliveryDate(e.target.value)} />
                  </Form.Group>
                </Col>
              )}
              <Col md="auto">
                <Button
                  variant="primary"
                  onClick={() => procurementUpdateMutation.mutate()}
                  disabled={procurementUpdateMutation.isPending}
                >
                  {procurementUpdateMutation.isPending && <Spinner as="span" animation="border" size="sm" className="me-2" />}
                  Update Status
                </Button>
              </Col>
            </Row>
          </Card.Body>
        </Card>
      )}

      <Tabs defaultActiveKey="details" className="mb-4">
        {/* Details Tab */}
        <Tab eventKey="details" title={<><FaFileAlt className="me-2" />Details</>}>
          <Row className="g-4">
            {/* Items Table — promoted directly under the header, into the space
                the removed Indent Information card vacated */}
            <Col xs={12}>
              <Card>
                <Card.Header>
                  <h5 className="mb-0">Items ({details.length})</h5>
                </Card.Header>
                <Card.Body className="p-0">
                  <div className="table-responsive">
                    <Table className="mb-0">
                      <thead className="bg-light">
                        <tr>
                          <th rowSpan={2}>#</th>
                          <th rowSpan={2}>Material Code</th>
                          <th rowSpan={2}>Description</th>
                          <th rowSpan={2}>Company</th>
                          <th rowSpan={2}>UOM</th>
                          <th rowSpan={2} className="text-end">Available Stock</th>
                          <th className="text-center" colSpan={3}>Quantity</th>
                          <th rowSpan={2}>Remarks</th>
                        </tr>
                        <tr>
                          <th className="text-end">Requested</th>
                          <th className="text-end">RM</th>
                          <th className="text-end">Dept Head</th>
                        </tr>
                      </thead>
                      <tbody>
                        {details.length === 0 ? (
                          <tr>
                            <td colSpan={10} className="text-center text-muted py-4">
                              No items found
                            </td>
                          </tr>
                        ) : (
                          // eslint-disable-next-line @typescript-eslint/no-explicit-any
                          details.map((item: any, index: number) => {
                            const qty = Number(item.quantity ?? item.requestedQuantity ?? 0);
                            // RM read-only display = rmQty ?? original (RM starts from the request).
                            // The Dept Head column intentionally has NO fallback: it stays BLANK until a
                            // Dept Head actually acts (deptQuantity is written), so it never inherits the
                            // RM value and imply an approval that hasn't happened. currentEffectiveQuantity
                            // (below) keeps the dept ?? rm ?? original fallback for EFFECTIVE-qty use.
                            const rmDisplay = Number(item.rmQuantity ?? qty);
                            // The single editable input is seeded from the effective (possibly reduced)
                            // quantity and routed to whichever sub-column is this user's turn to edit.
                            const effectiveQty = Number(item.currentEffectiveQuantity ?? item.quantity ?? item.requestedQuantity ?? 0);
                            // eslint-disable-next-line @typescript-eslint/no-explicit-any
                            const history: any[] = item.quantityHistory ?? [];
                            const norm = (s: any) => String(s ?? '').toUpperCase();
                            const rmEdit = history.find((h) => norm(h.stage) === 'RM');
                            const deptEdit = history.find((h) => norm(h.stage) === 'DEPTHEAD' || norm(h.stage) === 'DEPT_HEAD');
                            // Inline tooltip on an already-adjusted, read-only value: editor + timestamp
                            // (same audit data Pass 3 returns; just shown inline instead of a popover).
                            // eslint-disable-next-line @typescript-eslint/no-explicit-any
                            const withEdit = (value: number, edit: any) =>
                              edit ? (
                                <OverlayTrigger
                                  overlay={
                                    <Tooltip id={`qte-${item.id}-${norm(edit.stage)}`}>
                                      {stageLabel(edit.stage)}: {edit.newQuantity} — by {edit.editedByName || 'Unknown'},{' '}
                                      {formatDate(edit.editedAt, 'dd MMM yyyy HH:mm')}
                                    </Tooltip>
                                  }
                                >
                                  <span
                                    style={{ cursor: 'help' }}
                                    className="d-inline-flex align-items-center gap-1"
                                  >
                                    {value}
                                    <FaHistory className="text-muted" style={{ fontSize: '0.7em' }} />
                                  </span>
                                </OverlayTrigger>
                              ) : (
                                <span>{value}</span>
                              );
                            // eslint-disable-next-line @typescript-eslint/no-explicit-any
                            const qtyInput = (max: number) => {
                              const boxError = quantityError(qtyEdits[item.id] ?? effectiveQty);
                              return (
                                <div className="d-flex flex-column align-items-end">
                                  <Form.Control
                                    type="number"
                                    size="sm"
                                    {...QUANTITY_INPUT_PROPS}
                                    max={max}
                                    value={qtyEdits[item.id] ?? effectiveQty}
                                    onChange={(e) =>
                                      setQtyEdits((prev) => ({ ...prev, [item.id]: Number(e.target.value) }))
                                    }
                                    isInvalid={!!boxError}
                                    style={{ width: 90, textAlign: 'right' }}
                                  />
                                  {boxError
                                    ? <small className="text-danger">{boxError}</small>
                                    : <small className="text-muted">max: {max}</small>}
                                </div>
                              );
                            };
                            return (
                              <tr key={item.id || index}>
                                <td>{index + 1}</td>
                                <td><code>{item.materialCode || 'N/A'}</code></td>
                                <td>{item.materialDescription || item.materialName || 'N/A'}</td>
                                <td>{item.companies || '—'}</td>
                                <td><Badge bg="secondary">{item.unitOfMeasureCode || item.uomCode || 'N/A'}</Badge></td>
                                <td className="text-end">{item.currentStock ?? '—'}</td>
                                {/* Requested — the requester's original, always read-only */}
                                <td className="text-end">{qty}</td>
                                {/* RM — editable only on the L1 (RM/Supervisor) turn */}
                                <td className="text-end">
                                  {isL1Turn ? qtyInput(99999) : withEdit(rmDisplay, rmEdit)}
                                </td>
                                {/* Dept Head — editable only on the L2 turn; otherwise BLANK until a
                                    Dept Head has actually acted (deptQuantity set), never the RM value */}
                                <td className="text-end">
                                  {isL2Turn
                                    ? qtyInput(99999)
                                    : (item.deptQuantity != null
                                        ? withEdit(Number(item.deptQuantity), deptEdit)
                                        : <span className="text-muted">—</span>)}
                                </td>
                                <td>{item.purpose || item.remarks || '-'}</td>
                              </tr>
                            );
                          })
                        )}
                      </tbody>
                    </Table>
                  </div>
                </Card.Body>
              </Card>
            </Col>

            {/* Additional Information — comments & remarks preserved from the
                removed Indent Information card */}
            <Col lg={8}>
              <Card className="h-100">
                <Card.Header>
                  <h5 className="mb-0">Additional Information</h5>
                </Card.Header>
                <Card.Body>
                  {comments || remarks ? (
                    <Row className="g-3">
                      {comments && (
                        <Col sm={12}>
                          <div className="mb-3">
                            <small className="text-muted d-block">Comments</small>
                            <p className="mb-0">{comments}</p>
                          </div>
                        </Col>
                      )}
                      {remarks && (
                        <Col sm={12}>
                          <div>
                            <small className="text-muted d-block">Remarks</small>
                            <p className="mb-0">{remarks}</p>
                          </div>
                        </Col>
                      )}
                    </Row>
                  ) : (
                    <p className="text-muted mb-0">No additional information.</p>
                  )}
                </Card.Body>
              </Card>
            </Col>

            {/* Approval Info */}
            <Col lg={4}>
              <Card className="h-100">
                <Card.Header>
                  <h5 className="mb-0">Approval Status</h5>
                </Card.Header>
                <Card.Body>
                  {(() => {
                    // Stage states derive PURELY from the three-column workflow model —
                    // never from the Spring single-column status (legacy rows carry status=1
                    // as an active flag, which wrongly read as "not yet submitted"):
                    // RM Review:        approvedStatus 1=pending, 3=approved (4=legacy approved), 2=rejected
                    // Dept Head Review: finalStatus    1=pending, 4=approved (3/5=legacy approved), 2=rejected
                    // Procurement:      procurementStatus 4=arrived, 5+=sub-stage
                    const rmApproved = approvedStatusId === 3 || approvedStatusId === 4;
                    const rmRejected = approvedStatusId === 2;
                    const rmPending = approvedStatusId === 1;
                    const dhApproved = rmApproved && (finalStatusId === 4 || finalStatusId === 3 || finalStatusId === 5);
                    const dhRejected = rmApproved && finalStatusId === 2;
                    const dhPending = rmApproved && finalStatusId === 1;
                    const procReached = dhApproved;
                    const procDone = procReached && procurementStatusIdVal >= 5;

                    type StageState = 'done' | 'rejected' | 'pending' | 'unreached';
                    const stages: { label: string; state: StageState; detail?: React.ReactNode }[] = [
                      {
                        // Any persisted indent visible here has entered the workflow —
                        // this stage is always complete.
                        label: 'Submitted',
                        state: 'done',
                        detail: <span className="text-success">Submitted</span>,
                      },
                      {
                        label: 'RM Review',
                        state: rmRejected ? 'rejected' : rmApproved ? 'done' : rmPending ? 'pending' : 'unreached',
                        detail: rmRejected
                          ? <span className="text-danger">Rejected</span>
                          : rmApproved
                          ? (approvedByName
                              ? <span className="text-muted">{approvedByName}{approvedByDate && ` on ${formatDate(approvedByDate, 'dd MMM yyyy HH:mm')}`}</span>
                              : <span className="text-success">Approved</span>)
                          : rmPending
                          ? <span className="text-warning">Pending</span>
                          : undefined,
                      },
                      {
                        label: 'Dept Head Review',
                        state: dhRejected ? 'rejected' : dhApproved ? 'done' : dhPending ? 'pending' : 'unreached',
                        detail: dhRejected
                          ? <span className="text-danger">Rejected</span>
                          : dhApproved
                          ? (finalApprovedByName
                              ? <span className="text-muted">{finalApprovedByName}{finalApprovedDate && ` on ${formatDate(finalApprovedDate, 'dd MMM yyyy HH:mm')}`}</span>
                              : <span className="text-success">Approved</span>)
                          : dhPending
                          ? <span className="text-warning">Pending</span>
                          : undefined,
                      },
                      {
                        label: 'Procurement',
                        state: procDone ? 'done' : procReached ? 'pending' : 'unreached',
                        detail: procReached
                          ? <span className={procDone ? 'text-success' : 'text-warning'}>
                              {PROC_SUB_LABELS[procurementStatusIdVal] ?? 'Awaiting Procurement'}
                            </span>
                          : undefined,
                      },
                    ];

                    return (
                      <div className="approval-timeline">
                        {stages.map((stage, i) => (
                          <div className="d-flex mb-3" key={stage.label}>
                            <div
                              className={`rounded-circle me-3 d-flex align-items-center justify-content-center ${
                                stage.state === 'done' ? 'bg-success'
                                : stage.state === 'rejected' ? 'bg-danger'
                                : stage.state === 'pending' ? 'bg-warning'
                                : 'bg-secondary'
                              }`}
                              style={{ width: 32, height: 32, minWidth: 32 }}
                            >
                              {stage.state === 'done' ? <FaCheck className="text-white" />
                                : stage.state === 'rejected' ? <FaTimes className="text-white" />
                                : <span className="text-white">{i + 1}</span>}
                            </div>
                            <div className="flex-grow-1">
                              <strong className={stage.state === 'unreached' ? 'text-muted' : undefined}>{stage.label}</strong>
                              {stage.detail && <div className="small">{stage.detail}</div>}
                            </div>
                          </div>
                        ))}
                      </div>
                    );
                  })()}

                  {(approvedStatusId === 2 || finalStatusId === 2 || statusId === STATUS_REJECTED) && (
                    <Alert variant="danger" className="mt-3 mb-0">
                      <strong>{approvedStatusId === 2 ? 'Rejected by RM' : finalStatusId === 2 ? 'Rejected by Dept Head' : 'Rejected'}</strong>
                      {remarks && <div className="mt-2">{remarks}</div>}
                    </Alert>
                  )}
                </Card.Body>
              </Card>
            </Col>
          </Row>
        </Tab>
      </Tabs>

      {/* Approve Modal */}
      <Modal show={showApproveModal} onHide={() => setShowApproveModal(false)} centered>
        <Modal.Header closeButton>
          <Modal.Title>Approve Indent</Modal.Title>
        </Modal.Header>
        <Modal.Body>
          <p>Are you sure you want to approve indent <strong>{indent.indentNumber}</strong>?</p>
          <Form.Group>
            <Form.Label>Comments (Optional)</Form.Label>
            <Form.Control
              as="textarea"
              rows={3}
              value={approvalComments}
              onChange={(e) => setApprovalComments(e.target.value)}
              placeholder="Add any comments..."
            />
          </Form.Group>
          {approveQtyError && (
            <Alert variant="danger" className="mt-3 mb-0 py-2">{approveQtyError}. Correct the quantity box on the line first.</Alert>
          )}
        </Modal.Body>
        <Modal.Footer>
          <Button variant="secondary" onClick={() => setShowApproveModal(false)}>Cancel</Button>
          <Button
            variant="success"
            onClick={() => approveMutation.mutate()}
            disabled={approveMutation.isPending || !!approveQtyError}
          >
            {approveMutation.isPending && <Spinner as="span" animation="border" size="sm" className="me-2" />}
            Approve
          </Button>
        </Modal.Footer>
      </Modal>

      {/* Reject Modal */}
      <Modal show={showRejectModal} onHide={() => setShowRejectModal(false)} centered>
        <Modal.Header closeButton>
          <Modal.Title>Reject Indent</Modal.Title>
        </Modal.Header>
        <Modal.Body>
          <p>Are you sure you want to reject indent <strong>{indent.indentNumber}</strong>?</p>
          <Form.Group>
            <Form.Label>Rejection Reason <span className="text-danger">*</span></Form.Label>
            <Form.Control
              as="textarea"
              rows={3}
              value={rejectionReason}
              onChange={(e) => setRejectionReason(e.target.value)}
              placeholder="Provide a reason for rejection..."
              required
            />
          </Form.Group>
        </Modal.Body>
        <Modal.Footer>
          <Button variant="secondary" onClick={() => setShowRejectModal(false)}>Cancel</Button>
          <Button
            variant="danger"
            onClick={() => rejectMutation.mutate()}
            disabled={rejectMutation.isPending || !rejectionReason.trim()}
          >
            {rejectMutation.isPending && <Spinner as="span" animation="border" size="sm" className="me-2" />}
            Reject
          </Button>
        </Modal.Footer>
      </Modal>

      {/* Timeline Styles */}
      <style>{`
        .timeline {
          position: relative;
          padding-left: 30px;
        }
        .timeline::before {
          content: '';
          position: absolute;
          left: 8px;
          top: 0;
          bottom: 0;
          width: 2px;
          background: #dee2e6;
        }
        .timeline-item {
          position: relative;
          padding-bottom: 20px;
        }
        .timeline-marker {
          position: absolute;
          left: -26px;
          width: 14px;
          height: 14px;
          border-radius: 50%;
          border: 2px solid #fff;
          box-shadow: 0 0 0 2px currentColor;
        }
        .timeline-content {
          padding-left: 10px;
        }
      `}
      </style>
    </div>
  );
};

export default IndentDetailPage;
