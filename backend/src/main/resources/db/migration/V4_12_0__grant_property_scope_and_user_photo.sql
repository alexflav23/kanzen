-- F02 — per-grant property scope on permission_rules ("Scope lives on the grant, not the role").
-- NULL or empty array = grant applies to every property; non-empty uuid[] = grant applies only to those properties.
alter table permission_rules add column if not exists property_ids uuid[];

-- F01/F10 — profile photo document reference on users (mirrors employment_records.photo_document_id from V2_89_0)
-- so every signed-in user (sidebar account card + /api/me) can hold a profile photo.
alter table users add column if not exists photo_document_id uuid references documents(id);
