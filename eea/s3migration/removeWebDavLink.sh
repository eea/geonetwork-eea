#!/bin/bash
#
# Remove WebDAV datastore links from ISO 19115-3 records.
#
# 1. Search all records with linkUrl matching https://sdi.eea.europa.eu/webdav/datastore*
# 2. For each record, use the batch editing API to delete the matching
#    mdb:distributionInfo//mrd:onLine elements, and remove the
#    gco:nilReason="withheld" attribute on the Direct download link.
#
# Authentication: log in with a browser and copy the session cookies below
# (or export them before calling the script).
#
# Usage:
#   DRY_RUN=true  ./removeWebDavLink.sh   # preview only (default), writes diffs in $OUT_DIR
#   DRY_RUN=false ./removeWebDavLink.sh   # apply changes

#SERVER=${SERVER:-https://sdi.eea.europa.eu/catalogue}
SERVER=${SERVER:-http://localhost:8282/geonetwork}
TOKEN=${TOKEN:-}
JSESSIONID=${JSESSIONID:-}
GNSESSIONID=${GNSESSIONID:-}

DRY_RUN=${DRY_RUN:-true}
UPDATE_DATESTAMP=${UPDATE_DATESTAMP:-false}
# Also remove mrd:transferOptions left empty after removing the links
REMOVE_EMPTY_TRANSFER_OPTIONS=${REMOVE_EMPTY_TRANSFER_OPTIONS:-false}
# Also remove gco:nilReason="withheld" on the Direct download link (store link)
REMOVE_DOWNLOAD_WITHHELD=${REMOVE_DOWNLOAD_WITHHELD:-true}
DOWNLOAD_LINK_PREFIX=${DOWNLOAD_LINK_PREFIX:-https://sdi.eea.europa.eu/data/}
PAGE_SIZE=${PAGE_SIZE:-2000}
OUT_DIR=${OUT_DIR:-./output}

LINK_PREFIX="https://sdi.eea.europa.eu/webdav/datastore"
QUERY='linkUrl:/https:\\/\\/sdi\\.eea\\.europa\\.eu\\/webdav\\/datastore.*/'

if [ -z "$TOKEN" ] || [ -z "$JSESSIONID" ]; then
  echo "Set TOKEN and JSESSIONID (and GNSESSIONID if used) first."
  exit 1
fi

command -v jq >/dev/null || { echo "jq is required."; exit 1; }

mkdir -p "$OUT_DIR"
UUID_FILE="$OUT_DIR/uuids.txt"
REPORT_FILE="$OUT_DIR/report.csv"
: > "$UUID_FILE"
echo "uuid;status;response" > "$REPORT_FILE"

COOKIE="XSRF-TOKEN=$TOKEN; JSESSIONID=$JSESSIONID"
[ -n "$GNSESSIONID" ] && COOKIE="$COOKIE; GNSESSIONID=$GNSESSIONID"

gn_curl() {
  curl -s \
    -H 'Accept: application/json, text/plain, */*' \
    -H 'Content-Type: application/json;charset=UTF-8' \
    -H "X-XSRF-TOKEN: $TOKEN" \
    -H "Cookie: $COOKIE" \
    --compressed \
    "$@"
}


# --- 1. Collect all matching UUIDs first --------------------------------------
# (editing records changes the index, so do not page while editing)
echo "Searching records with $QUERY on $SERVER ..."
FROM=0
while :; do
  read -r -d '' ESQUERY << EOF
{
  "from": ${FROM},
  "size": ${PAGE_SIZE},
  "track_total_hits": true,
  "sort": [{"uuid": "asc"}],
  "query": {"query_string": {"query": "${QUERY}"}},
  "_source": {"includes": ["uuid"]}
}
EOF

  RESPONSE=$(gn_curl -X POST "$SERVER/srv/api/search/records/_search" --data-raw "$ESQUERY")
  if ! echo "$RESPONSE" | jq -e '.hits' >/dev/null 2>&1; then
    echo "Search failed: $RESPONSE"
    exit 1
  fi

  TOTAL=$(echo "$RESPONSE" | jq -r '.hits.total.value')
  COUNT=$(echo "$RESPONSE" | jq -r '.hits.hits | length')
  echo "$RESPONSE" | jq -r '.hits.hits[]._source.uuid' >> "$UUID_FILE"

  FROM=$((FROM + PAGE_SIZE))
  echo "  $(wc -l < "$UUID_FILE") / $TOTAL"
  [ "$COUNT" -lt "$PAGE_SIZE" ] && break
  [ "$FROM" -ge 10000 ] && { echo "WARNING: more than 10000 hits, rerun the script after this pass."; break; }
done

NB=$(wc -l < "$UUID_FILE")
echo "$NB record(s) to process (list in $UUID_FILE)."
[ "$NB" -eq 0 ] && exit 0


# --- 2. Batch edit each record -------------------------------------------------
XPATH="mdb:distributionInfo//mrd:onLine[starts-with(normalize-space(*/cit:linkage/gco:CharacterString), '${LINK_PREFIX}')]"
EDITS="{\"xpath\": \"${XPATH}\", \"value\": \"<gn_delete></gn_delete>\"}"
if [ "$REMOVE_DOWNLOAD_WITHHELD" = "true" ]; then
  # Direct download link is now protected by the store download privileges
  WITHHELD_XPATH="mdb:distributionInfo//mrd:onLine[starts-with(normalize-space(*/cit:linkage/gco:CharacterString), '${DOWNLOAD_LINK_PREFIX}')]/@gco:nilReason[. = 'withheld']"
  EDITS="$EDITS, {\"xpath\": \"${WITHHELD_XPATH}\", \"value\": \"<gn_delete></gn_delete>\"}"
fi
if [ "$REMOVE_EMPTY_TRANSFER_OPTIONS" = "true" ]; then
  EDITS="$EDITS, {\"xpath\": \"mdb:distributionInfo/*/mrd:transferOptions[count(*/*) = 0]\", \"value\": \"<gn_delete></gn_delete>\"}"
fi
EDITS="[$EDITS]"
echo "Edits: $EDITS"

I=0
while read -r uuid; do
  I=$((I + 1))
  echo "[$I/$NB] $uuid"

  if [ "$DRY_RUN" = "true" ]; then
    gn_curl -X POST \
      -H 'Accept: application/xml' \
      "$SERVER/srv/api/records/batchediting/preview?uuids=$uuid" \
      --data-raw "$EDITS" \
      -o "$OUT_DIR/$uuid.diff"
    echo "$uuid;preview;$OUT_DIR/$uuid.diff" >> "$REPORT_FILE"
  else
    RESULT=$(gn_curl -X PUT \
      "$SERVER/srv/api/records/batchediting?uuids=$uuid&updateDateStamp=$UPDATE_DATESTAMP" \
      --data-raw "$EDITS")
    STATUS=$(echo "$RESULT" | jq -r 'if .numberOfRecordNotFound > 0 then "notfound"
                                      elif .numberOfRecordsNotEditable > 0 then "noteditable"
                                      elif .numberOfRecordsWithErrors > 0 then "error"
                                      elif .numberOfRecordsUnchanged > 0 then "unchanged"
                                      elif .numberOfRecordsProcessed > 0 then "updated"
                                      else "unknown" end' 2>/dev/null || echo "error")
    echo "  $STATUS"
    echo "$uuid;$STATUS;$(echo "$RESULT" | tr -d '\n;')" >> "$REPORT_FILE"
  fi
done < "$UUID_FILE"

echo "Done. Report in $REPORT_FILE"
[ "$DRY_RUN" = "true" ] && echo "Dry run only. Check the diffs in $OUT_DIR then rerun with DRY_RUN=false."
