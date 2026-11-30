import React from 'react';
import { buildMaterialCardModel, NO_DESCRIPTION_TEXT } from '../../utils/materialCard';
import type { MaterialCardSource } from '../../utils/materialCard';

interface MaterialCardProps {
  /** The material to show. Content comes only from this object. */
  material: MaterialCardSource;
}

/**
 * The one material card: used for a picker result row and for the selected line on the indent and issue-note forms,
 * so the two can never drift apart. What each element says is decided by {@link buildMaterialCardModel}.
 */
const MaterialCard: React.FC<MaterialCardProps> = ({ material }) => {
  const card = buildMaterialCardModel(material);
  return (
    <div className="material-card" style={{ lineHeight: 1.3 }}>
      <div className="fw-bold text-primary material-card-heading" style={{ fontSize: '1.05rem' }}>
        {card.heading}
      </div>
      {!card.hasDescription && <div className="small text-muted material-card-no-description">{NO_DESCRIPTION_TEXT}</div>}
      <div className="small text-muted material-card-code">{card.codeLine}</div>
      <div className="small text-muted material-card-company">{card.companyLine}</div>
      <div className={`small fw-medium material-card-stock ${card.stockIsZero ? 'text-danger' : 'text-success'}`}>
        {card.stockLine}
      </div>
    </div>
  );
};

export default MaterialCard;
