import { clock, count, duration, rate, tick } from './format.js';
import { CLOCK_STEP_NANOS, enoughSamples } from './model.js';

const echarts = window.echarts;

/** Percentiles of 0 ns are real with a clock this coarse, and a log scale has no place for 0, so they sit on the edge. */
const LOWEST_NANOS = 10;
const log = (nanos) => Math.log10(Math.max(nanos, LOWEST_NANOS));

let colours = {};

export function readColours() {
    const style = getComputedStyle(document.documentElement);
    const get = (name) => style.getPropertyValue('--' + name).trim();
    colours = Object.fromEntries(
        ['surface', 'ink', 'ink-2', 'grid', 'axis', 'accent', 'line', 'wash', 'missing', 'p50', 'p99', 'p999'].map((name) => [name, get(name)]));
    colours.heat = [1, 2, 3, 4, 5, 6, 7].map((step) => get(`heat-${step}`));
}

function create(element) {
    const chart = echarts.init(element, null, { renderer: 'canvas' });
    new ResizeObserver(() => chart.resize()).observe(element);
    return chart;
}

const base = () => ({
    animation: false,
    textStyle: { fontFamily: 'system-ui, -apple-system, "Segoe UI", sans-serif' },
});

/** Everything is replaced except the tooltip, which has to survive a redraw under a resting pointer. */
function put(chart, { grid = [], xAxis = [], yAxis = [], series = [], title = { text: '' }, ...rest }) {
    chart.setOption({ ...rest, grid, xAxis, yAxis, series, title }, { replaceMerge: ['grid', 'xAxis', 'yAxis', 'series'] });
}

/** A log axis drawn on a linear one, so that we choose where the ticks go: 1-2-5 when close up, decades when not. */
function latencyAxis(min, max, minSteps = 4) {
    const ticks = [];
    for (const steps of [[1], [1, 3], [1, 2, 5]]) {
        ticks.length = 0;
        for (let decade = Math.floor(min); decade <= max; decade++) {
            for (const step of steps) {
                const at = decade + Math.log10(step);
                if (at >= min - 1e-9 && at <= max + 1e-9) {
                    ticks.push(at);
                }
            }
        }
        if (ticks.length >= minSteps) {
            break;
        }
    }
    return {
        type: 'value', min, max,
        axisLabel: { color: colours['ink-2'], fontSize: 11, customValues: ticks, formatter: (at) => tick(10 ** at), hideOverlap: true },
        axisTick: { show: false, customValues: ticks },
        axisLine: { show: false },
        splitLine: { customValues: ticks, lineStyle: { color: colours.grid } },
    };
}

const tooltip = () => ({
    show: true,
    backgroundColor: colours.surface, borderColor: colours.axis, borderWidth: 1, padding: [7, 10], confine: true,
    transitionDuration: 0, textStyle: { color: colours.ink, fontSize: 12 },
});

/** Process and stage names come off the network, so they go in as text and never as HTML. */
function tip(title, rows) {
    const root = document.createElement('div');
    const heading = root.appendChild(document.createElement('div'));
    heading.className = 'tip-title';
    heading.textContent = title;
    for (const [name, value] of rows) {
        const row = root.appendChild(document.createElement('div'));
        row.className = 'tip-row';
        row.appendChild(document.createElement('span')).textContent = name;
        row.appendChild(document.createElement('b')).textContent = value;
    }
    return root;
}

/** One row a stage: p50, p99 and p99.9 on one log axis. `rows` holds { heading } or { id, label, summary, live }. */
export class StagesChart {
    #chart;
    #element;
    #rows = [];
    #min = 1;
    #max = 4;

    constructor(element, onPick) {
        this.#element = element;
        this.#chart = create(element);
        this.#chart.getZr().on('click', (event) => {
            const row = this.#rows[Math.round(this.#chart.convertFromPixel({ yAxisIndex: 0 }, event.offsetY))];
            if (row?.id) {
                onPick(row.id);
            }
        });
    }

    draw(rows, selected) {
        this.#rows = rows;
        this.#element.style.minHeight = `${rows.length * 27 + 34}px`;
        this.#element.style.maxHeight = `${rows.length * 34 + 34}px`;
        const drawn = rows.map((row, index) => ({ ...row, index })).filter((row) => row.summary?.count > 0 && row.live);
        // The axis only ever grows, so that the rows do not slide about.
        for (const row of drawn) {
            this.#max = Math.max(this.#max, Math.ceil(log(row.summary.p999) * 2) / 2);
        }
        const axis = latencyAxis(this.#min, this.#max + 0.1, 3);
        const dots = (key, percentile) => ({
            type: 'scatter', symbolSize: 11, silent: true, z: 4,
            data: drawn.map((row) => {
                const few = !enoughSamples(row.summary.count, percentile);
                return {
                    value: [log(row.summary[key]), row.index],
                    // A grid line must not run through a number.
                    label: { backgroundColor: row.id === selected ? 'transparent' : colours.surface },
                    itemStyle: few
                        ? { opacity: 1, color: colours.surface, borderColor: colours[key], borderWidth: 2 }
                        : { opacity: 1, color: colours[key], borderColor: colours.surface, borderWidth: 2 },
                };
            }),
            label: {
                show: key !== 'p99', position: key === 'p50' ? 'left' : 'right', distance: 5,
                color: colours['ink-2'], fontSize: 11,
                formatter: ({ value }) => duration(rows[value[1]]?.summary?.[key]),
            },
        });
        put(this.#chart, {
            ...base(),
            grid: { left: 158, right: 44, top: 6, bottom: 24 },
            xAxis: axis,
            yAxis: {
                type: 'category', inverse: true, data: rows.map((_, index) => index),
                axisLine: { show: false }, axisTick: { show: false }, splitLine: { show: false },
                axisLabel: {
                    interval: 0, margin: 152, align: 'left', fontSize: 12,
                    formatter: (_, index) => {
                        const row = rows[index];
                        return row.heading ? `{heading|${row.heading}}` : `{${row.live ? 'stage' : 'dead'}|${row.label}}`;
                    },
                    rich: {
                        heading: { color: colours['ink-2'], fontSize: 11, fontWeight: 600 },
                        stage: { color: colours.ink, fontSize: 12 },
                        dead: { color: colours.axis, fontSize: 12 },
                    },
                },
            },
            tooltip: {
                ...tooltip(), trigger: 'axis',
                axisPointer: { type: 'shadow', axis: 'y', shadowStyle: { color: colours.missing } },
                formatter: ([first]) => {
                    const row = rows[first?.value[1]];
                    if (!row?.summary) {
                        return '';
                    }
                    const s = row.summary;
                    return tip(row.label, [['p50', duration(s.p50)], ['p90', duration(s.p90)], ['p99', duration(s.p99)],
                        ['p99.9', duration(s.p999)], ['max', duration(s.max)], ['mean', duration(s.mean)],
                        ['samples', count(s.count)]]);
                },
            },
            series: [
                {
                    type: 'custom', silent: true, z: 1,
                    data: rows.flatMap((row, index) => (row.id === selected ? [[0, index]] : [])),
                    renderItem: (params, api) => {
                        const height = api.size([0, 1])[1];
                        const y = api.coord([this.#min, api.value(1)])[1] - height / 2;
                        return { type: 'rect', shape: { x: 0, y, width: this.#chart.getWidth(), height, r: 4 }, style: { fill: colours.wash } };
                    },
                },
                {
                    type: 'custom', silent: true, z: 3,
                    markArea: {
                        silent: true, itemStyle: { color: colours.missing }, label: { show: false },
                        data: [[{ xAxis: this.#min }, { xAxis: log(CLOCK_STEP_NANOS) }]],
                    },
                    data: drawn.map((row) => [log(row.summary.p50), row.index, log(row.summary.p999)]),
                    renderItem: (params, api) => {
                        const from = api.coord([api.value(0), api.value(1)]);
                        const to = api.coord([api.value(2), api.value(1)]);
                        return {
                            type: 'line', shape: { x1: from[0], y1: from[1], x2: to[0], y2: to[1] },
                            style: { stroke: colours.axis, lineWidth: 2 },
                        };
                    },
                },
                dots('p50', 50), dots('p99', 99), dots('p999', 99.9),
                {
                    type: 'scatter', symbol: 'rect', symbolSize: [3, 14], silent: true, z: 5, itemStyle: { color: colours.ink, opacity: 1 },
                    data: drawn.filter((row) => row.summary.mean < 2 * CLOCK_STEP_NANOS).map((row) => [log(row.summary.mean), row.index]),
                },
            ],
        });
    }
}

/** The edges of bucket i on the log axis. The first one really starts at 0, and is drawn as wide as the next. */
function bucketEdges(bounds) {
    const edges = bounds.map(Math.log10);
    return edges.map((high, i) => [i === 0 ? high - (edges[1] - high) : edges[i - 1], high]);
}

function bucketName(bounds, i) {
    if (i === 0) {
        return `up to ${duration(bounds[0])}`;
    }
    return i === bounds.length - 1 ? `over ${duration(bounds[i - 1])}` : `${duration(bounds[i - 1])} to ${duration(bounds[i])}`;
}

/** First and last bucket with anything in it, and one spare each side. */
function usedBuckets(buckets) {
    const first = buckets.findIndex((each) => each > 0);
    return first < 0 ? null : [Math.max(0, first - 1), Math.min(buckets.length - 1, buckets.findLastIndex((each) => each > 0) + 1)];
}

export class Histogram {
    #chart;

    constructor(element) {
        this.#chart = create(element);
    }

    /** `range` is in bucket numbers, shared with the history so that both show the same latencies. */
    draw(bounds, buckets, range, percentiles) {
        const used = usedBuckets(buckets);
        if (!used || !range) {
            put(this.#chart, nothing('No samples'));
            return;
        }
        const edges = bucketEdges(bounds);
        const total = buckets.reduce((a, b) => a + b, 0);
        const axis = latencyAxis(edges[range[0]][0], edges[range[1]][1], 4);
        put(this.#chart, {
            ...base(),
            grid: { left: 50, right: 46, top: 44, bottom: 22 },
            xAxis: { ...axis, axisLine: { show: true, onZero: false, lineStyle: { color: colours.axis } } },
            yAxis: {
                type: 'value', splitNumber: 3, axisLabel: { color: colours['ink-2'], fontSize: 11, formatter: axisCount(Math.max(...buckets)) },
                splitLine: { lineStyle: { color: colours.grid } },
            },
            tooltip: {
                ...tooltip(), trigger: 'item',
                formatter: ({ value }) => tip(bucketName(bounds, value[3]), [['samples', count(value[2])],
                    ['share', `${(100 * value[2] / total).toPrecision(2)}%`]]),
            },
            series: [{
                type: 'custom', encode: { x: [0, 1], y: 2 },
                data: edges.map(([low, high], i) => [low, high, buckets[i], i]).filter((each) => each[2] > 0),
                renderItem: (params, api) => {
                    const [left, top] = api.coord([api.value(0), api.value(2)]);
                    const [right, bottom] = api.coord([api.value(1), 0]);
                    const width = Math.min(24, Math.max(1, right - left - 2));
                    const x = (left + right - width) / 2;
                    const height = Math.max(1, bottom - top);
                    const round = Math.min(4, width / 3, height);
                    return {
                        type: 'group',
                        children: [
                            { type: 'rect', shape: { x: left, y: params.coordSys.y, width: right - left, height: params.coordSys.height }, style: { fill: 'transparent' } },
                            { type: 'rect', shape: { x, y: bottom - height, width, height, r: [round, round, 0, 0] }, style: { fill: colours.accent } },
                        ],
                    };
                },
                markLine: {
                    silent: true, symbol: 'none', lineStyle: { color: colours['ink-2'], width: 1.5, type: [6, 4] },
                    data: staggered(percentiles, (this.#chart.getWidth() - 96) / (axis.max - axis.min)),
                },
            }],
        });
    }
}

/** Percentile lines, each name on the lowest level where it does not run into another. */
function staggered(percentiles, pixelsPerDecade) {
    const LABEL_PIXELS = 84;
    const ends = [];
    return percentiles.map(({ name, nanos }) => {
        const at = log(nanos);
        const x = at * pixelsPerDecade;
        let level = ends.findIndex((end) => x >= end);
        level = level < 0 ? ends.length : level;
        ends[level] = x + LABEL_PIXELS;
        return {
            xAxis: at,
            label: { formatter: `${name} ${duration(nanos)}`, color: colours.ink, fontSize: 11, distance: 4 + 13 * level },
        };
    });
}

/** 0, 2,000, 4,000 or 0, 5K, 10K: one style an axis. */
const axisCount = (most) => {
    const format = new Intl.NumberFormat('en', most >= 10_000 ? { notation: 'compact' } : {});
    return (value) => format.format(value);
};

const nothing = (text) => ({
    ...base(),
    tooltip: { show: false },
    title: { text, left: 'center', top: 'middle', textStyle: { color: colours['ink-2'], fontSize: 13, fontWeight: 400 } },
});

/** Every second as a column of buckets, with the percentiles over it. */
export class HistoryChart {
    #chart;

    constructor(element) {
        this.#chart = create(element);
    }

    draw(model, id, range) {
        if (!range) {
            put(this.#chart, nothing('No samples yet'));
            return;
        }
        const edges = bucketEdges(model.bounds);
        const { cells, most } = heatCells(model, id, edges);
        const heat = (samples) => colours.heat[Math.min(colours.heat.length - 1,
            Math.floor(colours.heat.length * Math.log(samples) / Math.log(most + 1)))];
        const axis = latencyAxis(edges[range[0]][0], edges[range[1]][1], 3);
        const gaps = model.gaps(id);
        const line = (key, name) => ({
            type: 'line', showSymbol: false, silent: true, z: 5, connectNulls: false,
            data: percentileLine(model, id, key, gaps),
            lineStyle: { color: colours.line, width: key === 'p50' ? 2 : 1.5 },
            itemStyle: { color: colours.line },
            endLabel: { show: gaps.at(-1)?.[1] !== model.time, formatter: name, color: colours.ink, fontSize: 11, distance: 6 },
            labelLayout: { moveOverlap: 'shiftY' },
        });
        put(this.#chart, {
            ...base(),
            grid: { left: 50, right: 46, top: 32, bottom: 22 },
            xAxis: {
                type: 'time', min: historyStart(model), max: model.time, splitLine: { show: false },
                axisLine: { lineStyle: { color: colours.axis } }, axisTick: { show: false }, splitNumber: 5,
                axisLabel: { color: colours['ink-2'], fontSize: 11, hideOverlap: true, formatter: clock },
                minInterval: 15_000,
            },
            yAxis: axis,
            tooltip: {
                ...tooltip(), trigger: 'axis',
                axisPointer: { type: 'line', lineStyle: { color: colours['ink-2'], type: 'solid' }, label: { show: false } },
                formatter: ([first]) => {
                    const stage = model.history.find((entry) => entry.time === first?.value[0])?.stages.get(id);
                    if (!stage) {
                        return '';
                    }
                    return tip(clock(first.value[0]), [['p99.9', duration(stage.p999)], ['p99', duration(stage.p99)],
                        ['p50', duration(stage.p50)], ['samples', count(stage.count)]]);
                },
            },
            series: [
                {
                    // Drawn in one go. Otherwise ECharts spreads this many cells over several frames, and the chart flickers.
                    type: 'custom', progressive: 0, silent: true, z: 2, clip: true, encode: { x: [0, 1], y: [2, 3] }, data: cells,
                    renderItem: (params, api) => {
                        const [left, bottom] = api.coord([api.value(0), api.value(2)]).map(Math.round);
                        const [right, top] = api.coord([api.value(1), api.value(3)]).map(Math.round);
                        const x = Math.max(left, params.coordSys.x);
                        return { type: 'rect', shape: { x, y: top, width: Math.max(0, right - x), height: bottom - top }, style: { fill: heat(api.value(4)) } };
                    },
                },
                {
                    ...line('p50', 'p50'),
                    markArea: {
                        silent: true, itemStyle: { color: colours.missing },
                        label: { color: colours['ink-2'], fontSize: 11, position: 'inside', rotate: 90 },
                        data: gaps.map(([from, to]) => [{ xAxis: from, name: to - from > (model.time - historyStart(model)) / 20 ? 'no data' : '' }, { xAxis: to }]),
                    },
                    markLine: {
                        silent: true, symbol: 'none', lineStyle: { color: colours['ink-2'], width: 1.5, type: [6, 4] },
                        data: model.events.map((event, i) => ({
                            xAxis: event.time,
                            // Two restarts close together would write over each other on one line.
                            label: { formatter: event.text, color: colours.ink, fontSize: 11, distance: i % 2 ? 17 : 4, ...beside(event.time, model) },
                        })),
                    },
                },
                line('p99', 'p99'),
                line('p999', 'p99.9'),
            ],
        });
    }
}

/** A minute wide at first, then as long as there is history. */
const historyStart = (model) => Math.min(model.time - 60_000, model.history[0].time);

/** A label near an edge of the chart is turned inwards. */
function beside(time, model) {
    const start = historyStart(model);
    const along = (time - start) / (model.time - start);
    return { align: along > 0.75 ? 'right' : along < 0.25 ? 'left' : 'center' };
}

function heatCells(model, id, edges) {
    const cells = [];
    let most = 1;
    let previous = null;
    for (const entry of model.history) {
        const stage = entry.stages.get(id);
        if (stage) {
            const from = previous !== null && entry.time - previous < 1500 ? previous : entry.time - 1000;
            stage.buckets.forEach((samples, i) => {
                if (samples > 0) {
                    most = Math.max(most, samples);
                    cells.push([from, entry.time, edges[i][0], edges[i][1], samples]);
                }
            });
        }
        previous = entry.time;
    }
    return { cells, most };
}

function percentileLine(model, id, key, gaps) {
    const points = [];
    for (const entry of model.history) {
        const stage = entry.stages.get(id);
        if (gaps.some(([from]) => from === points.at(-1)?.[0])) {
            points.push([entry.time - 1, null]);
        }
        points.push([entry.time, stage?.count > 0 ? log(stage[key]) : null]);
    }
    return points;
}

/** The buckets used by a stage anywhere in its history. */
export function bucketRange(model, id) {
    return usedBuckets(model.bucketsOver(id, Infinity));
}

/** The rate on one link over the history. */
export class Sparkline {
    #chart;

    constructor(element) {
        this.#chart = create(element);
    }

    draw(points, model) {
        put(this.#chart, {
            ...base(),
            grid: { left: 2, right: 2, top: 4, bottom: 2 },
            xAxis: { type: 'time', show: false, min: historyStart(model), max: model.time },
            yAxis: { type: 'value', show: false, min: 0, max: (value) => value.max || 1 },
            tooltip: {
                ...tooltip(), trigger: 'axis', confine: false, appendTo: 'body',
                axisPointer: { type: 'line', lineStyle: { color: colours['ink-2'], type: 'solid' } },
                formatter: ([point]) => tip(clock(point.value[0]), [['rate', rate(point.value[1])]]),
            },
            series: [{
                type: 'line', data: points, showSymbol: false, lineStyle: { color: colours.accent, width: 1.5 },
                itemStyle: { color: colours.accent }, areaStyle: { color: colours.wash },
            }],
        });
    }
}
