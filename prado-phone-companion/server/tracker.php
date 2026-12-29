<?php
// Ben Prado tracker endpoint — deploy at https://anwr.site/ben-prado/tracker
// (route /ben-prado/tracker to this file, or rename to index.php in that folder).
// Contract: screen POSTs {device,code,phone,points:[...]} or {alert,...};
// phone GETs ?device=Prado&code=... and receives {points,alert,alertTime}.
// Data is stored per pairing code (hashed filename) in ./data — keep it non-public.
header('Content-Type: application/json; charset=utf-8');
$dir = __DIR__ . '/data';
if (!is_dir($dir)) { mkdir($dir, 0700, true); }
function store_file($dir, $code) { return $dir . '/' . hash('sha256', $code) . '.json'; }
function load_store($file) {
    if (!file_exists($file)) return ['points'=>[], 'alert'=>null, 'alertTime'=>0];
    $d = json_decode(file_get_contents($file), true);
    return is_array($d) ? $d + ['points'=>[], 'alert'=>null, 'alertTime'=>0]
                        : ['points'=>[], 'alert'=>null, 'alertTime'=>0];
}
if ($_SERVER['REQUEST_METHOD'] === 'POST') {
    $in = json_decode(file_get_contents('php://input'), true);
    $code = trim($in['code'] ?? '');
    if ($code === '') { http_response_code(400); echo json_encode(['error'=>'code required']); exit; }
    $file = store_file($dir, $code);
    $fp = fopen($file . '.lock', 'c'); flock($fp, LOCK_EX);
    $store = load_store($file);
    if (!empty($in['points']) && is_array($in['points'])) {
        foreach ($in['points'] as $pt) {
            if (isset($pt['lat'], $pt['lon'])) $store['points'][] = $pt;
        }
        // keep last 2000 points only
        $store['points'] = array_slice($store['points'], -2000);
    }
    if (!empty($in['alert'])) {
        $store['alert'] = $in['alert'];
        $store['alertTime'] = $in['time'] ?? (int)(microtime(true)*1000);
        if (!empty($in['point'])) $store['points'][] = $in['point'];
    }
    file_put_contents($file, json_encode($store));
    flock($fp, LOCK_UN); fclose($fp);
    echo json_encode(['ok'=>true, 'stored'=>count($store['points'])]);
    exit;
}
$code = trim($_GET['code'] ?? '');
if ($code === '') { http_response_code(400); echo json_encode(['error'=>'code required']); exit; }
$store = load_store(store_file($dir, $code));
echo json_encode(['points'=>$store['points'], 'alert'=>$store['alert'], 'alertTime'=>$store['alertTime']]);
