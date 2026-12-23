-- The owner's own Jago pocket number each transaction used, digits only: the mail's "From" row
-- ("Source of fund" for partner payments, "From Pocket" for Sadaqah, "To" for money in).
-- Newer QRIS mails show only this number and no pocket name. The Worker stores it as read;
-- turning a number into a readable pocket name is left to the app.
ALTER TABLE transactions ADD COLUMN source_account TEXT;
