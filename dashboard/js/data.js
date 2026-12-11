// Empty household. The clock uses the frame's real time. Nothing here is sample people,
// events, weather, photos, or devices.
window.DATA = (function () {
  var n = 0, gid = 0;
  var routines = [
    { id: 'morning', name: 'Morning', range: '6 – 11 AM', from: 0, to: 11 },
    { id: 'after', name: 'Afternoon', range: '11 AM – 5 PM', from: 11, to: 17 },
    { id: 'evening', name: 'Evening', range: '5 – 10 PM', from: 17, to: 24 }
  ];
  var stores = [{ id: 'grocer', name: 'Grocer' }, { id: 'costco', name: 'Warehouse' }];
  var cats = ['Produce', 'Bakery', 'Meat & Fish', 'Dairy & Eggs', 'Pantry', 'Frozen', 'Snacks', 'Household'];
  return {
    people: [],
    family: { id: 'family', name: 'Family', color: '#111111', rgb: '17 17 17', ink: '#FFFFFF' },
    ALL: [],
    events: [],
    busyExtras: [],
    routines: routines,
    chores: [],
    stars: {},
    week: {},
    stores: stores,
    catOrder: { all: cats.slice(), grocer: cats.slice(), costco: cats.slice() },
    groceries: [],
    catalog: [],
    usuals: [],
    rooms: [],
    devices: [],
    climate: null,
    media: null,
    cameras: [],
    scenes: [],
    weather: null,
    photos: [],
    agents: [],
    _gid: function () { return 'g' + (++gid); },
    _eid: function () { return 'e' + (++n); }
  };
})();
