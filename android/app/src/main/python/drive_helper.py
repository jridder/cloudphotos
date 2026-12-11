"""iCloud Drive for the Android app's Files-app source (DriveProvider.kt).

Uses the session photos_helper's ICloudLibrary signed in with, so iCloud
Drive needs no sign-in of its own. Items are addressed by Apple's drivewsid;
"root" is the top of iCloud Drive.

Methods (all take and return JSON-able dicts, like photos_helper's):
  drive_list     {id}                         -> {folder: item, items: [item]}
  drive_item     {id, parent?}                -> item
  drive_download {id, parent?, path}          -> item  (the file, written to path)
  drive_upload   {parent, name, path, replace?}
                                              -> item  (replace: the id it supersedes)
  drive_mkdir    {parent, name}               -> item
  drive_rename   {id, parent?, name}          -> item
  drive_move     {id, parent?, to}            -> item
  drive_delete   {id, parent?}                -> {}    (to iCloud Drive's Recently Deleted)

parent (the folder an item is in) lets a file be found after a restart:
Apple only looks folders up by id.

item = {id, parent, name, folder, size, modified (ms), etag}
"""
import calendar
import os
import re
import threading
import time
from contextlib import closing

from photos_helper import HelperError

ROOT = "root"
FOLDER_TYPES = ("FOLDER", "APP_LIBRARY")
IO_CHUNK = 1024 * 1024


def _millis(value):
    """Apple's "2024-05-01T10:00:00Z" or "...-07:00" -> ms since 1970."""
    if not value:
        return None
    match = re.match(r"^(\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d)(?:\.\d+)?(Z|([+-])(\d\d):(\d\d))?$", value)
    if not match:
        return None
    seconds = calendar.timegm(time.strptime(match.group(1), "%Y-%m-%dT%H:%M:%S"))
    if match.group(3):
        offset = int(match.group(4)) * 3600 + int(match.group(5)) * 60
        seconds -= offset if match.group(3) == "+" else -offset
    return seconds * 1000


def _name(data):
    name = data.get("name") or ""
    if data.get("extension"):
        name = f"{name}.{data['extension']}"
    return name


class Drive:
    def __init__(self, library):
        self.library = library
        # drivewsid -> latest node data seen (from listings), so each call
        # needn't look its item up first.
        self.known = {}
        self.lock = threading.Lock()

    # ── plumbing ────────────────────────────────────────────────────────────

    def _service(self):
        api = self.library.api
        if api is None:
            raise HelperError("not_connected", "Not connected to iCloud.")
        try:
            return api.drive
        except Exception as exc:
            raise self._failure(exc)

    def _failure(self, exc):
        from photos_helper import signin_failure

        if isinstance(exc, HelperError):
            return exc
        code = getattr(exc, "code", None)
        if code in (401, 421) or (code is None and signin_failure(exc)):
            return HelperError("needs_signin", "iCloud needs you to sign in again.")
        text = str(exc)
        if "404" in text or "NOT_FOUND" in text:
            return HelperError("not_found", "That item is no longer in iCloud Drive.")
        if type(exc).__name__ in ("ConnectionError", "Timeout", "PyiCloudConnectionException"):
            return HelperError("offline", "Couldn't reach iCloud.")
        return HelperError("failed", text or type(exc).__name__)

    def _drivewsid(self, item_id):
        from pyicloud.services.drive import CLOUD_DOCS_ZONE_ID_ROOT

        return CLOUD_DOCS_ZONE_ID_ROOT if item_id in (None, "", ROOT) else item_id

    def _remember(self, data):
        if data.get("drivewsid"):
            with self.lock:
                old = self.known.get(data["drivewsid"], {})
                # A listing's entry lacks "items"; keep the parent's own fields.
                self.known[data["drivewsid"]] = {**old, **{k: v for k, v in data.items() if k != "items"}}
        return data

    def _fetch(self, item_id):
        """Fresh data for one item (a folder's includes its items)."""
        drive = self._service()
        wsid = self._drivewsid(item_id)
        with self.lock:
            share = self.known.get(wsid, {}).get("shareID")
        try:
            data = drive.get_node_data(wsid, share)
        except Exception as exc:
            raise self._failure(exc)
        if data.get("status") and data.get("status") != "OK" and "items" not in data and "name" not in data:
            raise HelperError("not_found", "That item is no longer in iCloud Drive.")
        self._remember(data)
        return data

    def _node(self, item_id, parent=None, fresh=False):
        """The item's node. Apple only looks folders up by id, so a file
        comes from its folder's listing (*parent*, or the one last seen)."""
        from pyicloud.services.drive import DriveNode

        wsid = self._drivewsid(item_id)
        with self.lock:
            data = self.known.get(wsid)
        if fresh or data is None or not data.get("etag"):
            if wsid.startswith("FILE"):
                parent = parent or (data or {}).get("parentId")
                if not parent:
                    raise HelperError("not_found", "That item is no longer in iCloud Drive.")
                data = None
                for child in self._fetch(parent).get("items", []):
                    self._remember(child)
                    if child.get("drivewsid") == wsid:
                        data = child
                if data is None:
                    raise HelperError("not_found", "That item is no longer in iCloud Drive.")
            else:
                data = self._fetch(item_id)
        return DriveNode(self._service(), dict(data))

    def _item(self, data):
        from pyicloud.services.drive import CLOUD_DOCS_ZONE_ID_ROOT

        wsid = data.get("drivewsid")
        folder = data.get("type") in FOLDER_TYPES or wsid == CLOUD_DOCS_ZONE_ID_ROOT
        parent = data.get("parentId")
        return {
            "id": ROOT if wsid == CLOUD_DOCS_ZONE_ID_ROOT else wsid,
            "parent": ROOT if parent == CLOUD_DOCS_ZONE_ID_ROOT else parent,
            "name": "iCloud Drive" if wsid == CLOUD_DOCS_ZONE_ID_ROOT else _name(data),
            "folder": folder,
            "size": None if folder else int(data.get("size") or 0),
            "modified": _millis(data.get("dateModified") or data.get("dateChanged")),
            "etag": data.get("etag"),
        }

    def _child_named(self, parent_id, name):
        for child in self._fetch(parent_id).get("items", []):
            self._remember(child)
            if _name(child) == name:
                return child
        raise HelperError("failed", f"iCloud didn't list {name} after saving it.")

    def _changed(self, response, fallback):
        """The item a mutation returned, or a fresh look-up."""
        items = (response or {}).get("items") or (response or {}).get("folders") or []
        if items and isinstance(items[0], dict) and items[0].get("drivewsid") and items[0].get("etag"):
            if items[0].get("status") not in (None, "OK"):
                raise HelperError("failed", f"iCloud refused that ({items[0]['status']}).")
            return self._remember(items[0])
        return fallback()

    # ── methods ─────────────────────────────────────────────────────────────

    def drive_list(self, params):
        data = self._fetch(params.get("id"))
        if "items" not in data:
            raise HelperError("not_found", "That folder is no longer in iCloud Drive.")
        items = []
        for child in data["items"]:
            self._remember(child)
            items.append(self._item(child))
        return {"folder": self._item(data), "items": items}

    def drive_item(self, params):
        return self._item(self._node(params.get("id"), params.get("parent"), fresh=True).data)

    def drive_download(self, params):
        node = self._node(params["id"], params.get("parent"))
        path = params["path"]
        os.makedirs(os.path.dirname(path), exist_ok=True)
        partial = path + ".part"
        try:
            with closing(node.open(stream=True)) as response, open(partial, "wb") as out:
                while True:
                    chunk = response.raw.read(IO_CHUNK)
                    if not chunk:
                        break
                    out.write(chunk)
            os.replace(partial, path)
        except Exception as exc:
            try:
                os.remove(partial)
            except OSError:
                pass
            raise self._failure(exc)
        return self._item(node.data)

    def drive_upload(self, params):
        parent = self._node(params.get("parent"))
        name = params["name"]
        path = params["path"]
        try:
            if params.get("replace"):
                # As icloud-linux does: iCloud Drive keeps the old one in
                # Recently Deleted, and the new one takes its name.
                try:
                    self._node(params["replace"], params.get("parent"), fresh=True).delete()
                except HelperError as exc:
                    if exc.code != "not_found":
                        raise
                with self.lock:
                    self.known.pop(params["replace"], None)
            mtime = os.path.getmtime(path)
            with open(path, "rb") as handle:
                parent.upload(_Named(handle, name), mtime=mtime, ctime=mtime)
        except Exception as exc:
            raise self._failure(exc)
        return self._item(self._child_named(params.get("parent"), name))

    def drive_mkdir(self, params):
        parent = self._node(params.get("parent"))
        name = params["name"]
        try:
            response = parent.mkdir(name)
        except Exception as exc:
            raise self._failure(exc)
        return self._item(self._changed(response, lambda: self._child_named(params.get("parent"), name)))

    def drive_rename(self, params):
        node = self._node(params["id"], params.get("parent"), fresh=True)
        try:
            response = node.rename(params["name"])
        except Exception as exc:
            raise self._failure(exc)
        return self._item(self._changed(response, lambda: self._node(params["id"], params.get("to") or params.get("parent"), fresh=True).data))

    def drive_move(self, params):
        node = self._node(params["id"], params.get("parent"), fresh=True)
        target = self._node(params["to"])
        try:
            response = self._service().move_nodes_to_node([node], target)
        except Exception as exc:
            raise self._failure(exc)
        return self._item(self._changed(response, lambda: self._node(params["id"], params.get("to") or params.get("parent"), fresh=True).data))

    def drive_delete(self, params):
        node = self._node(params["id"], params.get("parent"), fresh=True)
        try:
            node.delete()
        except Exception as exc:
            raise self._failure(exc)
        with self.lock:
            self.known.pop(node.data.get("drivewsid"), None)
        return {}


class _Named:
    """A file object that tells pyicloud the name to upload it as."""

    def __init__(self, handle, name):
        self.handle = handle
        self.name = name

    def __getattr__(self, attr):
        return getattr(self.handle, attr)

    def read(self, *args, **kwargs):
        return self.handle.read(*args, **kwargs)


class FakeDrive:
    """A folder standing in for iCloud Drive (tests): ids are paths under it."""

    def __init__(self, directory):
        self.top = os.path.join(directory, "drive")
        os.makedirs(self.top, exist_ok=True)

    def _path(self, item_id):
        path = os.path.normpath(os.path.join(self.top, "" if item_id in (None, "", ROOT) else item_id))
        if path != self.top and not path.startswith(self.top + os.sep):
            raise HelperError("not_found", "No such item.")
        if not os.path.exists(path):
            raise HelperError("not_found", "That item is no longer in iCloud Drive.")
        return path

    def _item(self, path):
        rel = os.path.relpath(path, self.top)
        folder = os.path.isdir(path)
        stat = os.stat(path)
        parent = os.path.dirname(rel)
        return {
            "id": ROOT if rel == "." else rel,
            "parent": None if rel == "." else (parent or ROOT),
            "name": "iCloud Drive" if rel == "." else os.path.basename(path),
            "folder": folder,
            "size": None if folder else stat.st_size,
            "modified": int(stat.st_mtime * 1000),
            "etag": str(stat.st_mtime_ns),
        }

    def drive_list(self, params):
        path = self._path(params.get("id"))
        time.sleep(0.5)  # like a network round trip
        return {"folder": self._item(path), "items": [self._item(os.path.join(path, n)) for n in sorted(os.listdir(path))]}

    def drive_item(self, params):
        return self._item(self._path(params.get("id")))

    def drive_download(self, params):
        import shutil

        source = self._path(params["id"])
        os.makedirs(os.path.dirname(params["path"]), exist_ok=True)
        shutil.copyfile(source, params["path"])
        return self._item(source)

    def drive_upload(self, params):
        import shutil

        if params.get("replace"):
            try:
                os.remove(self._path(params["replace"]))
            except HelperError:
                pass
        target = os.path.join(self._path(params.get("parent")), params["name"])
        shutil.copyfile(params["path"], target)
        return self._item(target)

    def drive_mkdir(self, params):
        target = os.path.join(self._path(params.get("parent")), params["name"])
        os.mkdir(target)
        return self._item(target)

    def drive_rename(self, params):
        source = self._path(params["id"])
        target = os.path.join(os.path.dirname(source), params["name"])
        os.rename(source, target)
        return self._item(target)

    def drive_move(self, params):
        source = self._path(params["id"])
        target = os.path.join(self._path(params["to"]), os.path.basename(source))
        os.rename(source, target)
        return self._item(target)

    def drive_delete(self, params):
        import shutil

        path = self._path(params["id"])
        shutil.rmtree(path) if os.path.isdir(path) else os.remove(path)
        return {}


def methods(library, fake_dir=None):
    drive = FakeDrive(fake_dir) if fake_dir else Drive(library)
    return {name: getattr(drive, name) for name in (
        "drive_list", "drive_item", "drive_download", "drive_upload",
        "drive_mkdir", "drive_rename", "drive_move", "drive_delete",
    )}
