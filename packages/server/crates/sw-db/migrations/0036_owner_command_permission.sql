-- Box-only (0.5.6): the owner's command permission is a real flag like any
-- member's, so an owner can turn their own commands off (#40). Owners used to
-- be always allowed while their row kept the column default 0.
UPDATE world_memberships SET can_use_commands = 1 WHERE role = 'owner';
