CREATE OR REPLACE FUNCTION growth_capture_purchase() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    entry_id text;
    kind text;
    happened timestamptz;
    gross bigint := 0;
    refund bigint := 0;
    currency text := coalesce(NEW.data->'real_money'->>'currency', '');
BEGIN
    IF TG_OP = 'INSERT' THEN
        kind := 'purchase';
        entry_id := 'purchase:' || NEW.id;
        happened := NEW.purchased_at;
        gross := coalesce((NEW.data->'real_money'->>'amount_minor')::bigint, 0);
        refund := coalesce((NEW.data->>'refunded_minor')::bigint, 0);
    ELSE
        refund := coalesce((NEW.data->>'refunded_minor')::bigint, 0)
            - coalesce((OLD.data->>'refunded_minor')::bigint, 0);
        IF refund = 0 OR currency = '' THEN
            RETURN NEW;
        END IF;
        kind := 'refund';
        entry_id := 'refund:' || NEW.id || ':' || txid_current();
        happened := statement_timestamp();
    END IF;
    INSERT INTO growth_outbox (id,kind,player,payload,due)
    VALUES (entry_id,'economy',NEW.player_uuid::text,
        jsonb_build_object('ID',entry_id,'Kind',kind,'Player',NEW.player_uuid,'At',happened,
            'Product',NEW.data->>'product_id','Currency',currency,'Gross',gross,'Refund',refund),
        statement_timestamp())
    ON CONFLICT (id) DO NOTHING;
    RETURN NEW;
END
$$;

CREATE OR REPLACE FUNCTION growth_capture_checkout() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    entry_id text;
    happened timestamptz := statement_timestamp();
BEGIN
    entry_id := 'checkout:' || split_part(NEW.operation_key, ':', 2);
    INSERT INTO growth_outbox (id,kind,player,payload,due)
    VALUES (entry_id,'economy',NEW.player_uuid::text,
        jsonb_build_object('ID',entry_id,'Kind','checkout','Player',NEW.player_uuid,'At',happened),happened)
    ON CONFLICT (id) DO NOTHING;
    RETURN NEW;
END
$$;

CREATE OR REPLACE TRIGGER growth_purchase_event AFTER INSERT OR UPDATE OF data ON economy_purchases
FOR EACH ROW EXECUTE FUNCTION growth_capture_purchase();
CREATE OR REPLACE TRIGGER growth_checkout_event AFTER INSERT ON economy_operations
FOR EACH ROW WHEN (NEW.operation_key LIKE 'checkout-url:%') EXECUTE FUNCTION growth_capture_checkout();
