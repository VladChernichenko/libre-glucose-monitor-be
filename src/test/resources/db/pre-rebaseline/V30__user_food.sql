-- A person's own products, from a label photo or numbers they typed. Per 100 g, private to the user,
-- and preferred over the shared catalog.
CREATE TABLE user_food (
    user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    name TEXT NOT NULL,
    carbs_100g DOUBLE PRECISION NOT NULL,
    fiber_100g DOUBLE PRECISION NOT NULL,
    protein_100g DOUBLE PRECISION NOT NULL,
    fat_100g DOUBLE PRECISION NOT NULL,
    serving_g DOUBLE PRECISION NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now(),
    PRIMARY KEY (user_id, name)
);
