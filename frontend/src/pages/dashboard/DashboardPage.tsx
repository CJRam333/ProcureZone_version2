import React from 'react';
import { Card, Col, Row } from 'react-bootstrap';
import { Link } from 'react-router-dom';
import { useQuery } from '@tanstack/react-query';
import {
  FaFileAlt,
  FaClipboardList,
  FaHourglassHalf,
} from 'react-icons/fa';
import { PageHeader, LoadingSpinner } from '../../components/common';
import { useAuth } from '../../contexts/AuthContext';
import { dashboardApi } from '../../api';
import { pendingCountText, pendingTilePath } from '../../utils/pendingWork';

/**
 * Dashboard — deliberately minimal. Three cards:
 *   1. Welcome-back
 *   2. Quick Actions
 *   3. Pending work (D13): only what is waiting on a person, per role. Each tile is one number and opens the
 *      list it counts (the server builds the number and the list from the same method, so they always agree).
 * The former "Latest Activity" feed was removed: it listed every recent document whatever its status, which is
 * exactly what the dashboard must not do.
 */
const DashboardPage: React.FC = () => {
  const { user, hasAnyRole } = useAuth();
  // Quick Actions visibility, derived per-role. DEPTHEAD was previously missing from both (symptom
  // 5). The Quick Actions card renders only if at least one action is available — a role with no
  // actions (e.g. PROCUREMENT, which creates neither indents nor issue notes) sees no card at all.
  const canCreateIndent = hasAnyRole(['SUPERADMIN', 'ADMIN', 'USER', 'SUPERVISOR', 'DEPTHEAD']);
  const canCreateIssueNote = hasAnyRole(['SUPERADMIN', 'ADMIN', 'USER', 'ISSUECONFIRM', 'SUPERVISOR', 'DEPTHEAD']);
  const hasAnyQuickAction = canCreateIndent || canCreateIssueNote;

  // Identity-aware key (+ staleTime:0 + refetchOnMount:'always') so one viewer's tiles are never served to another
  // identity under the same key, and every visit revalidates. refetchInterval keeps an open dashboard current;
  // safe because this is a read-only display (no editable form bound to the data).
  const { data: pending, isLoading } = useQuery({
    queryKey: ['dashboard', 'pending', user?.employeeNumber, user?.roles],
    queryFn: () => dashboardApi.getPendingSummary(),
    enabled: !!user,
    staleTime: 0,
    refetchOnMount: 'always',
    refetchInterval: 30000,
  });

  return (
    <div>
      <PageHeader title="Dashboard" />

      {/* 1 — Welcome back */}
      <Card className="mb-4 border-0 shadow-sm">
        <Card.Body>
          <h5 className="mb-1">
            Welcome back, {user?.displayName || user?.employeeName || user?.username || 'User'}!
          </h5>
        </Card.Body>
      </Card>

      {/* 2 — Quick Actions (only rendered when the role has at least one action) */}
      {hasAnyQuickAction && (
        <Card className="mb-4 border-0 shadow-sm">
          <Card.Header className="bg-transparent border-0">
            <h5 className="mb-0">Quick Actions</h5>
          </Card.Header>
          <Card.Body>
            <div className="d-flex flex-wrap gap-2">
              {canCreateIndent && (
                <Link to="/indents/new" className="btn btn-primary">
                  <FaFileAlt className="me-2" /> Create Indent
                </Link>
              )}
              {canCreateIssueNote && (
                <Link to="/issue-notes/new" className="btn btn-secondary">
                  <FaClipboardList className="me-2" /> Create Issue Note
                </Link>
              )}
            </div>
          </Card.Body>
        </Card>
      )}

      {/* 3 — Pending work: only what is waiting on a person */}
      <Card className="mb-4 border-0 shadow-sm">
        <Card.Header className="bg-transparent border-0">
          <h5 className="mb-0 d-flex align-items-center">
            <FaHourglassHalf className="me-2 text-primary" /> Pending
          </h5>
          <small className="text-muted">
            Only what is waiting on someone. Drafts, rejected and completed documents are not counted.
          </small>
        </Card.Header>
        <Card.Body>
          {isLoading ? (
            <LoadingSpinner />
          ) : !pending || pending.tiles.length === 0 ? (
            <div className="text-center text-muted">Nothing is waiting for you.</div>
          ) : (
            <Row className="g-3">
              {pending.tiles.map((tile) => {
                const path = pendingTilePath(tile);
                const body = (
                  <div className="border rounded p-3 h-100 bg-white">
                    <div className="display-6 fw-semibold text-primary">{pendingCountText(tile.count)}</div>
                    <div className="text-muted">{tile.label}</div>
                  </div>
                );
                return (
                  <Col key={tile.key} xs={12} sm={6} lg={4}>
                    {path ? (
                      <Link to={path} className="text-decoration-none d-block h-100">{body}</Link>
                    ) : (
                      body
                    )}
                  </Col>
                );
              })}
            </Row>
          )}
        </Card.Body>
      </Card>
    </div>
  );
};

export default DashboardPage;
