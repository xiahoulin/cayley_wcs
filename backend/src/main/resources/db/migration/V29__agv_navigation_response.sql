-- Preserve the actual 13051/60000 acknowledgement separately from WCS messages.
alter table wcs_agv_navigation_command add column response_payload text;
