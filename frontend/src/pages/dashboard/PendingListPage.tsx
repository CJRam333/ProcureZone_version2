import React from 'react';
import { Badge, Card, Table } from 'react-bootstrap';
import { Link, useNavigate, useParams } from 'react-router-dom';
import { useQuery } from '@tanstack/react-query';
import { format } from 'date-fns';
import { PageHeader, LoadingSpinner } from '../../components/common';
import { useAuth } from '../../contexts/AuthContext';
import { dashboardApi } from '../../api';
import { pendingDetailPath } from '../../utils/pendingWork';

/**
 * The documents behind one dashboard tile (D13). The server produces the tile's number and this list from the
 * same method, so the count on the dashboard always equals the number of rows here.
 */
const PendingListPage: React.FC = () => {
  const { key = '' } = useParams<{ key: string }>();
  const { user } = useAuth();
  const navigate = useNavigate();

  const { data, isLoading, error } = useQuery({
    queryKey: ['dashboard', 'pending-list', key, user?.employeeNumber, user?.roles],
    queryFn: () => dashboardApi.getPendingList(key),
    enabled: !!user && key.length > 0,
    staleTime: 0,
    refetchOnMount: 'always',
    refetchInterval: 30000,
    retry: false,
  });

  const formatDate = (value: string | null | undefined): string => {
    if (!value) return '—';
    const d = new Date(value);
    return isNaN(d.getTime()) ? '—' : format(d, 'dd MMM yyyy, HH:mm');
  };

  return (
    <div>
      <PageHeader
        title={data?.tile.label ?? 'Pending'}
        breadcrumbs={[{ label: 'Dashboard', path: '/dashboard' }, { label: 'Pending' }]}
      />
      <Card className="border-0 shadow-sm">
        <Card.Body className="p-0">
          {isLoading ? (
            <LoadingSpinner />
          ) : error ? (
            <div className="p-4 text-center text-muted">
              This list is not available to you. <Link to="/dashboard">Back to the dashboard</Link>
            </div>
          ) : !data || data.items.length === 0 ? (
            <div className="p-4 text-center text-muted">Nothing is waiting here.</div>
          ) : (
            <div className="table-responsive">
              <Table className="mb-0" hover>
                <thead className="table-light">
                  <tr>
                    <th>Type</th>
                    <th>Number</th>
                    <th>Raised by</th>
                    <th>Date</th>
                    <th>Stage</th>
                    <th>Waiting for</th>
                  </tr>
                </thead>
                <tbody>
                  {data.items.map((item) => (
                    <tr
                      key={`${item.type}-${item.id}`}
                      style={{ cursor: 'pointer' }}
                      onClick={() => navigate(pendingDetailPath(item))}
                    >
                      <td>
                        <Badge bg={item.type === 'INDENT' ? 'info' : 'secondary'}>
                          {item.type === 'INDENT' ? 'Indent' : 'Issue Note'}
                        </Badge>
                      </td>
                      <td>
                        <span className="fw-medium text-primary">{item.number}</span>
                      </td>
                      <td>{item.raiserName || '—'}</td>
                      <td>{formatDate(item.date)}</td>
                      <td>{item.stage}</td>
                      <td>{item.heldBy || '—'}</td>
                    </tr>
                  ))}
                </tbody>
              </Table>
            </div>
          )}
        </Card.Body>
      </Card>
    </div>
  );
};

export default PendingListPage;
