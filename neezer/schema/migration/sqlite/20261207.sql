-- The owner of the uploads that were there before 20260730. That migration
-- compared the path ("Uploads/<user id>/", the id WITH its dashes) with user.id
-- as it is stored here (32 hexadecimal digits, no dash): nothing matched, and
-- those private uploads stayed everybody's. The dashed form is rebuilt, and
-- only a row with no owner is filled, so replaying it changes nothing.
-- (track_analysis.style is widened to 64 on the engines that enforce a length:
-- this one does not, the base schema alone changes.)
UPDATE track
   SET owner_id = (
        SELECT u.id FROM user u
         WHERE track.path LIKE '%/Uploads/'
               || substr(u.id, 1, 8) || '-' || substr(u.id, 9, 4) || '-'
               || substr(u.id, 13, 4) || '-' || substr(u.id, 17, 4) || '-'
               || substr(u.id, 21) || '/%'
   )
 WHERE owner_id IS NULL AND path LIKE '%/Uploads/%';
