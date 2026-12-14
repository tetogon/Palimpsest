//! Repeating to-dos (spec §6.3, `due` and `repeat`): days are counted from 1970-01-01, in
//! the phone's own calendar, which the app passes in as "today".

/// How often a to-do comes back.
#[derive(uniffi::Enum, Clone, Copy, Debug, PartialEq, Eq)]
pub enum RepeatUnit {
    Day,
    Week,
    Month,
    Year,
}

#[derive(uniffi::Record, Clone, Debug, PartialEq, Eq)]
pub struct Repeat {
    pub unit: RepeatUnit,
    /// Every this many units, 1..=999.
    pub every: u32,
    /// Weeks only: bit 0 = Monday … bit 6 = Sunday; 0 = the due date's weekday.
    pub weekdays: u8,
    /// Months and years: the day of the month, 1..=31, cut to the month's length; 0 = the
    /// due date's. Kept so that a to-do on the 31st comes back on the 31st after February.
    pub day: u8,
}

pub const MAX_EVERY: u32 = 999;

impl Repeat {
    /// `unit u8 (1 day, 2 week, 3 month, 4 year) ‖ every u16 LE ‖ weekdays u8 ‖ day u8`.
    pub fn encode(&self) -> Vec<u8> {
        let unit = match self.unit {
            RepeatUnit::Day => 1u8,
            RepeatUnit::Week => 2,
            RepeatUnit::Month => 3,
            RepeatUnit::Year => 4,
        };
        let every = (self.every.clamp(1, MAX_EVERY) as u16).to_le_bytes();
        vec![unit, every[0], every[1], self.weekdays & 0x7F, self.day.min(31)]
    }

    /// None for anything malformed or from a later version: the to-do then just does not repeat.
    pub fn decode(b: &[u8]) -> Option<Repeat> {
        let [unit, e0, e1, weekdays, day] = *b else { return None };
        let unit = match unit {
            1 => RepeatUnit::Day,
            2 => RepeatUnit::Week,
            3 => RepeatUnit::Month,
            4 => RepeatUnit::Year,
            _ => return None,
        };
        let every = u16::from_le_bytes([e0, e1]) as u32;
        if !(1..=MAX_EVERY).contains(&every) || weekdays > 0x7F || day > 31 {
            return None;
        }
        Some(Repeat { unit, every, weekdays, day })
    }

    /// The rule as stored for a to-do due on `due`: an empty weekday set or day of the month
    /// is taken from it.
    pub fn anchored(&self, due: u32) -> Repeat {
        let mut r = self.clone();
        r.every = r.every.clamp(1, MAX_EVERY);
        match r.unit {
            RepeatUnit::Week if r.weekdays == 0 => r.weekdays = 1 << weekday(due),
            RepeatUnit::Month | RepeatUnit::Year if r.day == 0 => r.day = civil(due).2 as u8,
            _ => {}
        }
        r
    }

    fn occurs(&self, anchor: u32, d: u32) -> bool {
        match self.unit {
            RepeatUnit::Day => (d - anchor) % self.every == 0,
            RepeatUnit::Week => {
                let weeks = week(d) - week(anchor);
                weeks % self.every == 0 && self.weekdays & (1 << weekday(d)) != 0
            }
            RepeatUnit::Month | RepeatUnit::Year => {
                let (ay, am, _) = civil(anchor);
                let (y, m, dd) = civil(d);
                let months = (y - ay) * 12 + m as i64 - am as i64;
                let step = if self.unit == RepeatUnit::Year { 12 * self.every as i64 } else { self.every as i64 };
                months % step == 0 && dd == (self.day as u32).clamp(1, days_in_month(y, m))
            }
        }
    }

    /// The first day after `due` on which the to-do comes again that is also after `today`:
    /// done on time or late, it comes back next time; done early, the time after its due date.
    /// The series stays on the due date's rhythm (every other week stays on its weeks).
    pub fn next(&self, due: u32, today: u32) -> u32 {
        let r = self.anchored(due);
        let after = due.max(today);
        // Jumps close to `after` first, so that a to-do left for years costs no long walk.
        let mut d = match r.unit {
            RepeatUnit::Day => due + (after - due) / r.every * r.every,
            RepeatUnit::Week => due + (after - due) / (7 * r.every) * (7 * r.every),
            _ => due,
        };
        loop {
            d += 1;
            if d > after && r.occurs(due, d) {
                return d;
            }
            // Months: at most a few years of days to the next one; never more than that.
            if d - after > 400 * 12 * r.every.max(1) {
                return after + 1;
            }
        }
    }

    /// The first day from `today` on which a to-do with this rule and no due date falls.
    pub fn first(&self, today: u32) -> u32 {
        match self.unit {
            RepeatUnit::Week if self.weekdays != 0 => (today..today + 7).find(|d| self.weekdays & (1 << weekday(*d)) != 0).unwrap_or(today),
            RepeatUnit::Month | RepeatUnit::Year if self.day != 0 => {
                let (y, m, dd) = civil(today);
                let here = (self.day as u32).clamp(1, days_in_month(y, m));
                if dd <= here {
                    days(y, m, here)
                } else {
                    let (y, m) = if m == 12 { (y + 1, 1) } else { (y, m + 1) };
                    days(y, m, (self.day as u32).clamp(1, days_in_month(y, m)))
                }
            }
            _ => today,
        }
    }
}

/// 0 = Monday … 6 = Sunday (1970-01-01 was a Thursday).
pub fn weekday(d: u32) -> u32 {
    (d + 3) % 7
}

/// Weeks since the Monday before 1970-01-01.
fn week(d: u32) -> u32 {
    (d + 3) / 7
}

fn leap(y: i64) -> bool {
    (y % 4 == 0 && y % 100 != 0) || y % 400 == 0
}

fn days_in_month(y: i64, m: u32) -> u32 {
    match m {
        2 if leap(y) => 29,
        2 => 28,
        4 | 6 | 9 | 11 => 30,
        _ => 31,
    }
}

/// Year, month, day of a day number (H. Hinnant's algorithm).
pub fn civil(d: u32) -> (i64, u32, u32) {
    let z = d as i64 + 719_468;
    let era = z.div_euclid(146_097);
    let doe = z - era * 146_097;
    let yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let day = (doy - (153 * mp + 2) / 5 + 1) as u32;
    let month = if mp < 10 { mp + 3 } else { mp - 9 } as u32;
    (yoe + era * 400 + i64::from(month <= 2), month, day)
}

/// The day number of a date.
pub fn days(y: i64, m: u32, d: u32) -> u32 {
    let y = if m <= 2 { y - 1 } else { y };
    let era = y.div_euclid(400);
    let yoe = y - era * 400;
    let mp = (m as i64 + 9) % 12;
    let doy = (153 * mp + 2) / 5 + d as i64 - 1;
    let doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
    (era * 146_097 + doe - 719_468) as u32
}

#[cfg(test)]
mod tests {
    use super::*;

    fn rule(unit: RepeatUnit, every: u32) -> Repeat {
        Repeat { unit, every, weekdays: 0, day: 0 }
    }

    #[test]
    fn calendar_round_trips() {
        assert_eq!(civil(0), (1970, 1, 1));
        assert_eq!(days(2024, 2, 29), days(2024, 3, 1) - 1);
        for d in [0, 59, 365, 11_016, 19_782, 20_000, 30_000] {
            let (y, m, dd) = civil(d);
            assert_eq!(days(y, m, dd), d);
        }
        assert_eq!(weekday(days(2026, 12, 7)), 0, "a Monday");
    }

    #[test]
    fn days_come_back_after_today_on_their_rhythm() {
        let r = rule(RepeatUnit::Day, 1);
        assert_eq!(r.next(100, 100), 101, "done on the day");
        assert_eq!(r.next(100, 103), 104, "done late: tomorrow, not the days missed");
        assert_eq!(r.next(105, 100), 106, "done early: after the due date");
        let r = rule(RepeatUnit::Day, 3);
        assert_eq!(r.next(100, 104), 106);
        assert_eq!(r.next(100, 1_000_000), 1_000_000 + (3 - (1_000_000 - 100) % 3));
    }

    #[test]
    fn weeks_keep_their_days_and_their_weeks() {
        let mon = days(2026, 12, 7);
        // Monday, Wednesday, Friday.
        let r = Repeat { unit: RepeatUnit::Week, every: 1, weekdays: 0b10101, day: 0 };
        assert_eq!(r.next(mon, mon), mon + 2);
        assert_eq!(r.next(mon + 4, mon + 4), mon + 7);
        // Every other week, on the due date's weekday.
        let r = rule(RepeatUnit::Week, 2);
        assert_eq!(r.next(mon, mon), mon + 14);
        assert_eq!(r.next(mon, mon + 15), mon + 28);
        assert_eq!(r.first(mon), mon);
        let fri = Repeat { unit: RepeatUnit::Week, every: 1, weekdays: 0b10000, day: 0 };
        assert_eq!(fri.first(mon), mon + 4);
    }

    #[test]
    fn months_stay_on_their_day_and_years_on_theirs() {
        let jan31 = days(2027, 1, 31);
        let r = rule(RepeatUnit::Month, 1).anchored(jan31);
        let feb = r.next(jan31, jan31);
        assert_eq!(civil(feb), (2027, 2, 28));
        assert_eq!(civil(r.next(feb, feb)), (2027, 3, 31), "back on the 31st");
        let r = rule(RepeatUnit::Month, 3);
        assert_eq!(civil(r.next(days(2026, 11, 15), days(2026, 11, 15))), (2027, 2, 15));
        let leap_day = days(2028, 2, 29);
        let r = rule(RepeatUnit::Year, 1).anchored(leap_day);
        assert_eq!(civil(r.next(leap_day, leap_day)), (2029, 2, 28));
        let on15 = Repeat { unit: RepeatUnit::Month, every: 1, weekdays: 0, day: 15 };
        assert_eq!(civil(on15.first(days(2026, 12, 20))), (2027, 1, 15));
        assert_eq!(civil(on15.first(days(2026, 12, 10))), (2026, 12, 15));
    }

    #[test]
    fn rules_round_trip_and_bad_ones_are_dropped() {
        let r = Repeat { unit: RepeatUnit::Week, every: 2, weekdays: 0b11111, day: 0 };
        assert_eq!(Repeat::decode(&r.encode()), Some(r));
        assert_eq!(Repeat::decode(&[9, 1, 0, 0, 0]), None);
        assert_eq!(Repeat::decode(&[1, 0, 0, 0, 0]), None);
        assert_eq!(Repeat::decode(&[1, 1, 0, 0]), None);
    }
}
