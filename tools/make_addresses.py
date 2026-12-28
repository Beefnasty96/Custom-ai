"""Makes the house number files the Maps tab downloads, one for each US state.

    pip install duckdb pyarrow fsspec aiohttp numpy regex
    python tools/make_addresses.py WORK_FOLDER fetch     # about 4 GB: the US part of Overture Maps' addresses, and the Census Bureau's ranges
    python tools/make_addresses.py WORK_FOLDER prepare   # one spelling for streets, towns and numbers
    python tools/make_addresses.py WORK_FOLDER build [STATE ...]

The results are WORK_FOLDER/out/<state>.addr, kept on the `addresses` branch. AddressBook.kt reads them.

Each is an SQLite file. `points` has one row for each street, town and ZIP code, with its houses by number as
variable-length integers: the number, latitude and longitude, each as the difference from the one before, in 1/100,000 degree.
`ranges` has the blocks where no single house is known: the first number, the last one, and the line of the street.
"""

import concurrent.futures as cf, glob, math, multiprocessing, os, re, sqlite3, sys, time, urllib.request, zipfile

import duckdb, fsspec, numpy as np, pyarrow as pa, pyarrow.compute as pc, pyarrow.parquet as pq

from address_words import key

WORK = os.path.abspath(sys.argv[1]) if len(sys.argv) > 1 else "."
RELEASE = "release/2026-12-16.0/theme=addresses/"
OVERTURE = "https://overturemaps-us-west-2.s3.amazonaws.com/"
CENSUS = "https://www2.census.gov/geo/tiger/TIGER2026/ADDRFEAT/"


def web(url):
    return urllib.request.urlopen(url, timeout=300).read()


def us_groups(name):
    """The parts of one file that can have US addresses in them."""
    fs = fsspec.filesystem("http", client_kwargs={"trust_env": True})
    md = pq.ParquetFile(fs.open(OVERTURE + name, block_size=1 << 20)).metadata
    column = [md.schema.column(i).path for i in range(md.num_columns)].index("country")
    stats = [md.row_group(g).column(column).statistics for g in range(md.num_row_groups)]
    return name, [g for g, s in enumerate(stats) if s and s.min and s.min <= "US" <= s.max]


def county(name):
    path = f"{WORK}/tiger/{name}"
    if not os.path.exists(path):
        data = web(CENSUS + name)
        # The server answers with a web page for a file it won't give, which was one county in Montana.
        if data[:2] != b"PK":
            print("not available:", name)
            return
        with open(path + ".part", "wb") as f:
            f.write(data)
        os.rename(path + ".part", path)


def fetch():
    for d in ("us", "tiger", "out"):
        os.makedirs(f"{WORK}/{d}", exist_ok=True)
    files = re.findall(r"<Key>(.*?)</Key>", web(f"{OVERTURE}?list-type=2&prefix={RELEASE}").decode())
    with cf.ThreadPoolExecutor(8) as ex:
        found = [x for x in ex.map(us_groups, files) if x[1]]
    with cf.ProcessPoolExecutor(4) as ex:
        list(ex.map(go, enumerate(found)))
    with cf.ThreadPoolExecutor(4) as ex:
        list(ex.map(county, sorted(set(re.findall(r"tl_2026_\d{5}_addrfeat\.zip", web(CENSUS).decode())))))


def go(x):
    i, (k, gs) = x
    fs = fsspec.filesystem("http", client_kwargs={"trust_env": True})
    f = pq.ParquetFile(fs.open(OVERTURE + k, cache_type="none"), pre_buffer=True)
    w = None
    for j in range(0, len(gs), 32):
        t = f.read_row_groups(
            gs[j : j + 32],
            columns=["number", "street", "postal_city", "postcode", "address_levels", "country", "bbox.xmin", "bbox.ymin", "sources.list.element.dataset"],
        )
        t = t.filter(pc.equal(t["country"], "US"))
        st = pc.struct_field(pc.list_element(t["address_levels"], 0), "value")
        city = pa.chunked_array([pa.array([(v[1]["value"] if v and len(v) > 1 else None) for v in t["address_levels"].to_pylist()], pa.string())])
        out = pa.table(
            {
                "number": t["number"],
                "street": t["street"],
                "city": city,
                "pcity": t["postal_city"],
                "zip": t["postcode"],
                "st": st,
                "lon": pc.struct_field(t["bbox"], "xmin"),
                "lat": pc.struct_field(t["bbox"], "ymin"),
                "src": pc.struct_field(pc.list_element(t["sources"], 0), "dataset"),
            }
        )
        if w is None:
            w = pq.ParquetWriter(f"{WORK}/us/{i:02d}.parquet", out.schema, compression="zstd")
        w.write_table(out)
    w.close()


def clean(s):
    if s.upper().endswith(" CDP"):
        return None  # the Census Bureau's own areas, not names people use
    s = re.sub(r"\(.*?\)", "", s.upper()).strip(" ,.")
    s = re.sub(r"^(CITY|TOWN|VILLAGE|BOROUGH|TOWNSHIP|CHARTER TOWNSHIP|MUNICIPALITY) OF ", "", s)
    s = re.sub(r" (CDP|TOWNSHIP|TWP|CHARTER TOWNSHIP|BOROUGH)$", "", s).strip()
    if len(s) <= 3 or re.search(r"\d|UNINC|COUNTY|UNKNOWN|NONE|N/A|OUTSIDE|RURAL|^NOT ", s):
        return None
    return re.sub(r"[A-Z]+('[A-Z]+)?", lambda m: m[0].capitalize(), s)


def prepare():
    t = time.time()
    c = duckdb.connect(f"{WORK}/work.db")
    c.sql("set memory_limit='10GB'")
    # Mono County's list asks for a license the others don't.
    c.sql(f"create or replace view a as select * from '{WORK}/us/*.parquet' where src is distinct from 'us/ca/mono'")
    S = [r[0] for r in c.sql("select distinct street from a where street is not null").fetchall()]
    print(len(S), time.time() - t, flush=True)
    with multiprocessing.Pool(4) as p:
        K = p.map(key, S, 20000)
    k = pa.table({"street": S, "k": K})
    c.sql("create or replace table keys as select * from k where length(k)>0")
    print("keys", time.time() - t, flush=True)
    T = [r[0] for r in c.sql("select city from a where city is not null union select pcity from a where pcity is not null").fetchall()]
    tt = pa.table({"raw": T, "nice": pa.array([clean(x) for x in T], pa.string())})
    c.sql("create or replace table townnames as select * from tt")
    print(len(T))
    c.sql("""create or replace table p as with x as (
      select a.st, k.k, trim(upper(a.number)) num, try_cast(left(a.zip,5) as int) zip, tp.nice pn, tc.nice cn,
        round(a.lat*1e5)::int lat, round(a.lon*1e5)::int lon
      from a join keys k using(street) left join townnames tp on tp.raw=a.pcity left join townnames tc on tc.raw=a.city where a.number is not null and a.lat between 17 and 72 and a.lon between -180 and -64),
     n as (select *, case
        when st='NY' and zip//100 in (110,111,113,114,116) and regexp_matches(num,'^\\d{1,3}-\\d{1,3}$') then try_cast(split_part(num,'-',1)||lpad(split_part(num,'-',2),2,'0') as bigint)
        when regexp_matches(num,'^[NSEW]\\d+([NSEW]\\d+)?$') then try_cast(regexp_replace(num,'[NSEW]','','g') as bigint)
        else try_cast(regexp_extract(num,'^\\d+') as bigint) end n from x)
     select st,k,n::int n,coalesce(zip,0) zip,coalesce(pn,cn) town,case when cn<>pn then cn end also,lat,lon from n where n between 1 and 99999999""")
    print(c.sql("select count(*) from p"), time.time() - t)
    c.sql(
        """create or replace table zips as select zip,arg_max(town,m) town from (select zip,town,count(*) m from p where zip>0 and town is not null group by 1,2) group by 1"""
    )
    print(c.sql("select count(*) from zips"), time.time() - t)


FIPS = dict(
    x.split(":")
    for x in "01:AL 02:AK 04:AZ 05:AR 06:CA 08:CO 09:CT 10:DE 11:DC 12:FL 13:GA 15:HI 16:ID 17:IL 18:IN 19:IA 20:KS 21:KY 22:LA 23:ME 24:MD 25:MA 26:MI 27:MN 28:MS 29:MO 30:MT 31:NE 32:NV 33:NH 34:NJ 35:NM 36:NY 37:NC 38:ND 39:OH 40:OK 41:OR 42:PA 44:RI 45:SC 46:SD 47:TN 48:TX 49:UT 50:VT 51:VA 53:WA 54:WV 55:WI 56:WY".split()
)
NAMES = dict(
    x.split(":")
    for x in """AL:alabama AK:alaska AZ:arizona AR:arkansas CA:california CO:colorado CT:connecticut DE:delaware DC:district-of-columbia FL:florida
GA:georgia HI:hawaii ID:idaho IL:illinois IN:indiana IA:iowa KS:kansas KY:kentucky LA:louisiana ME:maine MD:maryland MA:massachusetts MI:michigan
MN:minnesota MS:mississippi MO:missouri MT:montana NE:nebraska NV:nevada NH:new-hampshire NJ:new-jersey NM:new-mexico NY:new-york NC:north-carolina
ND:north-dakota OH:ohio OK:oklahoma OR:oregon PA:pennsylvania RI:rhode-island SC:south-carolina SD:south-dakota TN:tennessee TX:texas UT:utah
VT:vermont VA:virginia WA:washington WV:west-virginia WI:wisconsin WY:wyoming""".split()
)
CODE = {v: k for k, v in FIPS.items()}


def varints(v):
    """values (n,c) -> bytes and end offset of every row"""
    n, c = v.shape
    u = v.reshape(-1).astype(np.uint64)
    ln = np.ones(len(u), np.int64)
    for i in range(1, 6):
        ln += u >= (1 << (7 * i))
    end = np.cumsum(ln)
    start = end - ln
    out = np.zeros(int(end[-1]), np.uint8)
    for i in range(6):
        m = ln > i
        out[start[m] + i] = ((u[m] >> np.uint64(7 * i)) & np.uint64(127)).astype(np.uint8) | np.where(ln[m] > i + 1, 128, 0).astype(np.uint8)
    return out.tobytes(), end.reshape(n, c)[:, -1]


zz = lambda a: np.where(a >= 0, 2 * a, -2 * a - 1)


def vi(out, u):
    while u > 127:
        out.append(u & 127 | 128)
        u >>= 7
    out.append(u)


def z(x):
    return 2 * x if x >= 0 else -2 * x - 1


def ranges(st):
    """numpy columns for every side of a street with numbers, plus where its line is"""
    S = []
    for f in sorted(glob.glob(f"{WORK}/tiger/tl_2026_{CODE[st]}*_addrfeat.zip")):
        zf = zipfile.ZipFile(f)
        b = f.split("/")[-1][:-4]
        d = zf.read(b + ".dbf")
        s = zf.read(b + ".shp")
        x = np.frombuffer(zf.read(b + ".shx"), ">i4", offset=100).reshape(-1, 2)
        n = int.from_bytes(d[4:8], "little")
        h = int.from_bytes(d[8:10], "little")
        rl = int.from_bytes(d[10:12], "little")
        fields = {}
        o = 1
        for i in range(32, h - 1, 32):
            nm = d[i : i + 11].split(b"\0")[0].decode()
            fields[nm] = (o, d[i + 16])
            o += d[i + 16]
        dt = np.dtype({"names": list(fields), "formats": [f"S{w}" for _, w in fields.values()], "offsets": [p for p, _ in fields.values()], "itemsize": rl})
        r = np.frombuffer(d, dt, n, h)
        off = x[:, 0].astype(np.int64) * 2 + 8
        for a in "LR":
            fr, to, zp = r[a + "FROMHN"], r[a + "TOHN"], r["ZIP" + a]
            for i in np.flatnonzero(fr != b""):
                z = zp[i].decode().strip()
                x = num(st, fr[i].decode().strip(), z)
                y = num(st, to[i].decode().strip(), z)
                nm = r["FULLNAME"][i].decode("utf8", "replace").strip()
                if x is None or y is None or not nm:
                    continue
                o = int(off[i])
                bb = np.frombuffer(s, "<f8", 4, o + 4)
                S.append((sys.intern(nm), x, y, int(z or 0), f, o, int((bb[1] + bb[3]) / 2 * 1e5), int((bb[0] + bb[2]) / 2 * 1e5)))
    return S


def num(st, t, zp):
    if "-" in t:
        a, _, b = t.partition("-")
        if not (a.isdigit() and b.isdigit()):
            return None
        if st == "NY" and zp[:3] in ("110", "111", "113", "114", "116"):
            return int(a + b.zfill(2))
        return int(a)
    return int(t) if t.isdigit() else None


def simple(p, tol=8e-5):
    k = math.cos(math.radians(p[0][1]))
    keep = {0, len(p) - 1}
    st = [(0, len(p) - 1)]
    while st:
        a, b = st.pop()
        if b - a < 2:
            continue
        ax, ay = p[a][0] * k, p[a][1]
        dx, dy = p[b][0] * k - ax, p[b][1] - ay
        L = math.hypot(dx, dy) or 1e-12
        m, j = max(
            (abs((p[i][0] * k - ax) * dy - (p[i][1] - ay) * dx) / L if L > 1e-11 else math.hypot(p[i][0] * k - ax, p[i][1] - ay), i) for i in range(a + 1, b)
        )
        if m > tol:
            keep.add(j)
            st += [(a, j), (j, b)]
    return [p[i] for i in sorted(keep)]


def build(st):
    t = time.time()
    c = duckdb.connect()
    c.sql("set threads=2; set memory_limit='5GB'; set preserve_insertion_order=false")
    c.sql(f"attach '{WORK}/work.db' as w (read_only)")
    c.sql(
        f"""create table q as with x as (select k,n,p.zip,coalesce(p.town,z.town) town,also,lat,lon from w.p p left join w.zips z on z.zip=p.zip where st='{st}')
      select k,n,zip,coalesce(town,'') town,coalesce(max(also),'') also,case when zip=0 and town is null then (lat//10000)*1000+(lon//10000) else 0 end cell,arg_min(lat,lat) lat,arg_min(lon,lat) lon from x group by k,n,zip,town,cell"""
    )
    # ranges with no known house in them
    S = ranges(st)
    K = {}
    rows = []
    for i, (nm, x, y, zp, f, o, la, lo) in enumerate(S):
        k = K.get(nm)
        if k is None:
            k = K[nm] = key(nm)
        if not k:
            continue
        rows.append((i, k, x, y, zp, la, lo))
    kept = []
    had = bool(rows)
    if rows:
        cols = list(zip(*rows))
        r = pa.table(dict(i=cols[0], k=cols[1], a=cols[2], b=cols[3], zip=cols[4], lat=cols[5], lon=cols[6]))
        c.sql("create table r as select * from r")
        c.sql("create table qc as select distinct k,n,lat//2000 y,lon//2000 x from q")
        c.sql(
            """create table hit as select distinct i from (select i,k,a,b,lat//2000+dy y,lon//2000+dx x from r,(values(-1),(0),(1)) a(dy),(values(-1),(0),(1)) b(dx)) r join qc using(k,y,x) where qc.n between least(a,b) and greatest(a,b) and (qc.n%2=a%2 or a%2<>b%2)"""
        )
        kept = c.sql("select k,zip,i,a,b from r where i not in (select i from hit) order by k,zip,least(a,b)").fetchall()
    del rows
    L = {}
    last = None
    for i in sorted((x[2] for x in kept), key=lambda i: (S[i][4], i)):
        f, o = S[i][4], S[i][5]
        if f != last:
            s = zipfile.ZipFile(f).read(f.split("/")[-1][:-4] + ".shp")
            last = f
        parts, pts = np.frombuffer(s, "<i4", 2, o + 36)
        p = np.frombuffer(s, "<f8", 2 * int(pts), o + 44 + 4 * int(parts)).reshape(-1, 2).tolist()
        L[i] = [(round(y * 1e5), round(x * 1e5)) for x, y in simple(p)]
    R = []
    cur = None
    for k, zp, i, a, b in kept:
        q = L[i]
        if cur is None or cur[0] != (k, zp):
            cur = [(k, zp), q[0], q[0], bytearray()]
            R.append(cur)
        out = cur[3]
        vi(out, a)
        vi(out, z(b - a))
        vi(out, len(q))
        la, lo = cur[2]
        for y, x in q:
            vi(out, z(y - la))
            vi(out, z(x - lo))
            la, lo = y, x
        cur[2] = (la, lo)
    # points
    names = [
        x[0]
        for x in c.sql(
            "select k from (select distinct k from q union select distinct k from " + ("r where i not in (select i from hit)" if had else "q") + ") order by k"
        ).fetchall()
    ]
    names = sorted(names, key=lambda s: s.encode())
    nid = {k: i for i, k in enumerate(names)}
    nt = pa.table({"k": names, "id": list(range(len(names)))})
    towns = c.sql("select town,also from (select distinct town,also from q) where town<>'' order by 1,2").fetchall()
    tid = {x: i + 1 for i, x in enumerate(towns)}
    # one row per street, town and ZIP code; "also" is the commonest other name
    g = c.sql("""create table g as select k,town,zip,cell,mode(also) also from q group by 1,2,3,4""")
    d = c.sql(
        "select nt.id,g.town,g.also,q.zip,q.cell,q.n,q.lat,q.lon from q join g using(k,town,zip,cell) join nt on nt.k=q.k order by nt.id,q.town,q.zip,q.cell,q.n"
    ).fetchnumpy()
    out = f"{WORK}/out/{NAMES[st]}.addr"
    if os.path.exists(out):
        os.remove(out)
    q = sqlite3.connect(out)
    q.executescript("""PRAGMA page_size=4096; PRAGMA journal_mode=OFF; PRAGMA synchronous=OFF;
      CREATE TABLE towns(id INTEGER PRIMARY KEY, name TEXT, also TEXT);
      CREATE TABLE names(words TEXT PRIMARY KEY, id INTEGER) WITHOUT ROWID;
      CREATE TABLE points(name INTEGER, part INTEGER, town INTEGER, zip INTEGER, lat INTEGER, lon INTEGER, data BLOB, PRIMARY KEY(name, part)) WITHOUT ROWID;
      CREATE TABLE ranges(name INTEGER, part INTEGER, zip INTEGER, lat INTEGER, lon INTEGER, data BLOB, PRIMARY KEY(name, part)) WITHOUT ROWID;
      PRAGMA user_version=1;""")
    q.executemany("insert into names values(?,?)", ((k, i) for k, i in nid.items()))
    used = {}
    m = len(d["id"])
    if m:
        ch = np.ones(m, bool)
        same = np.ones(m - 1, bool)
        for f in ("id", "zip", "cell"):
            same &= np.asarray(d[f][1:] == d[f][:-1])
        tw = np.asarray(d["town"].astype(str))
        same &= tw[1:] == tw[:-1]
        ch[1:] = ~same
        st0 = np.flatnonzero(ch)
        V = np.zeros((m, 3), np.int64)
        for j, f in enumerate(("n", "lat", "lon")):
            v = np.asarray(d[f]).astype(np.int64)
            e = v.copy()
            e[1:] -= v[:-1]
            e[st0] = v[st0] if j == 0 else 0
            V[:, j] = e if j == 0 else zz(e)
        blob, end = varints(V)
        ends = np.append(end[st0[1:] - 1], len(blob))
        beg = np.append(0, ends[:-1])
        I = d["id"][st0].tolist()
        Z = d["zip"][st0].tolist()
        LA = d["lat"][st0].tolist()
        LO = d["lon"][st0].tolist()
        T = tw[st0].tolist()
        A = d["also"][st0].tolist()

        def rs():
            last = -1
            part = 0
            for j in range(len(st0)):
                part = part + 1 if I[j] == last else 0
                last = I[j]
                tn = T[j]
                w = 0
                if tn:
                    w = used.setdefault((tn, A[j]), len(used) + 1)
                yield I[j], part, w, Z[j], LA[j], LO[j], blob[beg[j] : ends[j]]

        q.executemany("insert into points values(?,?,?,?,?,?,?)", rs())
    q.executemany("insert into towns values(?,?,?)", ((i, a, b or None) for (a, b), i in used.items()))

    def rr():
        last = None
        part = 0
        for (k, zp), o, _, b in R:
            part = part + 1 if k == last else 0
            last = k
            yield nid[k], part, zp, o[0], o[1], bytes(b)

    q.executemany("insert into ranges values(?,?,?,?,?,?)", rr())
    q.commit()
    q.execute("VACUUM")
    q.close()
    r = (st, m, len(S), len(kept), round(os.path.getsize(out) / 1e6, 1), round(time.time() - t))
    print(*r, flush=True)


if __name__ == "__main__":
    step, states = sys.argv[2], sys.argv[3:] or list(CODE)
    if step == "fetch":
        fetch()
    elif step == "prepare":
        prepare()
    elif step == "build":
        with multiprocessing.Pool(2, maxtasksperchild=1) as pool:
            list(pool.imap_unordered(build, states, 1))
