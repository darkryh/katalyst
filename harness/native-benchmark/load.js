// One global arrival schedule and one latency distribution across all instances.
import http from 'k6/http';
import exec from 'k6/execution';
import {Counter, Trend} from 'k6/metrics';

const n = Number(__ENV.APPS), rate = Number(__ENV.RATE);
const duration = __ENV.SECONDS_IN_RUN + 's';
const routes = ['json', 'large', 'id', 'page', 'write'];
const times = routes.map(route => new Trend('time_' + route, true));
const bad = new Counter('non2xx'), failed = new Counter('network_errors');
const scenario = rate
    ? {executor: 'constant-arrival-rate', rate, timeUnit: '1s', preAllocatedVUs: 64}
    : {executor: 'constant-vus', vus: 40};
export const options = {
    scenarios: {mix: {...scenario, duration, gracefulStop: '6s'}},
    summaryTrendStats: ['med', 'p(99)', 'count'],
    maxRedirects: 0,
};

function request(app, route) {
    return http.request(route === 'write' ? 'POST' : 'GET', 'http://app' + app + ':8080/' + route,
        null, {timeout: '5s'});
}

export function setup() {
    if (__ENV.CHECK !== 'yes') return;
    for (let i = 0; i < n; i++) {
        for (const route of routes) {
            const r = request(i, route);
            const body = r.json();
            const expected = {json: 'ok', large: 'x'.repeat(8192), id: 'item-42', write: 'written'};
            const valid = route === 'page'
                ? body.length === 20 && body.every((row, j) => row.id === 42+j && row.name === 'item-' + (42+j))
                : body.id === 42 && body.name === expected[route];
            if (r.status !== 200 || !valid) throw new Error('bad ' + route + ' from app' + i);
        }
    }
}

export default function () {
    const index = exec.scenario.iterationInTest;
    const route = (Math.floor(index / n) + index % n) % routes.length;
    const r = request(index % n, routes[route]);
    times[route].add(r.timings.duration);
    bad.add(r.status && (r.status < 200 || r.status >= 300) ? 1 : 0);
    failed.add(r.status === 0 ? 1 : 0);
}

export function handleSummary(data) {
    const value = name => data.metrics[name].values;
    const latency = name => ({p50: value(name).med, p99: value(name)['p(99)'], count: value(name).count});
    const result = {
        ...latency('http_req_duration'), rps: value('http_reqs').rate,
        non2xx: value('non2xx').count, network: value('network_errors').count,
        dropped: data.metrics.dropped_iterations ? value('dropped_iterations').count : 0,
        routes: Object.fromEntries(routes.map(route => [route, latency('time_' + route)])),
    };
    return {stdout: JSON.stringify(result)};
}
